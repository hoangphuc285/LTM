package server;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;

public class ClientSession implements Runnable {
    private final Socket clientSocket;
    private final UserManager userManager;
    private final FileManager fileManager;
    private final ServerGUI gui;
    private final String clientIp;

    private BufferedReader reader;
    private BufferedWriter writer;

    private String pendingUser = null;
    private String currentUser = null;
    private boolean isLoggedIn = false;
    private String currentPath = "/";
    private String renameFromPath = null;
    private long restOffset = 0; // Offset khôi phục tải dở dang (Lệnh REST)

    // Socket phục vụ Kênh dữ liệu
    private ServerSocket passiveServerSocket = null;

    public ClientSession(Socket socket, UserManager userManager, FileManager fileManager, ServerGUI gui, String clientIp) {
        this.clientSocket = socket;
        this.userManager = userManager;
        this.fileManager = fileManager;
        this.gui = gui;
        this.clientIp = clientIp;
    }

    @Override
    public void run() {
        try {
            reader = new BufferedReader(new InputStreamReader(clientSocket.getInputStream()));
            writer = new BufferedWriter(new OutputStreamWriter(clientSocket.getOutputStream()));

            sendResponse(FTPResponse.R_220_WELCOME);

            String line;
            while ((line = reader.readLine()) != null) {
                FTPCommandParser parsed = new FTPCommandParser(line);
                String cmd = parsed.getCommand();
                String arg = parsed.getArgument();

                gui.log("[Client " + clientIp + "]: " + line);

                if ("QUIT".equals(cmd)) {
                    sendResponse(FTPResponse.R_221_GOODBYE);
                    break;
                }

                handleCommand(cmd, arg);
            }
        } catch (IOException e) {
            gui.log("Lỗi phiên làm việc [" + clientIp + "]: " + e.getMessage());
        } finally {
            closeSession();
        }
    }

    private void handleCommand(String command, String argument) throws IOException {
        switch (command) {
            case "USER":
                if (userManager.userExists(argument)) {
                    pendingUser = argument;
                    sendResponse(FTPResponse.R_331_NEED_PASS + argument);
                } else {
                    sendResponse(FTPResponse.R_530_AUTH_FAILED);
                }
                break;

            case "PASS":
                if (pendingUser != null && userManager.authenticate(pendingUser, argument)) {
                    currentUser = pendingUser;
                    isLoggedIn = true;
                    pendingUser = null;
                    gui.updateClientUser(clientIp, currentUser);
                    gui.log("Client [" + clientIp + "] đăng nhập thành công tài khoản: " + currentUser);
                    sendResponse(FTPResponse.R_230_LOGGED_IN);
                } else {
                    gui.log("Client [" + clientIp + "] đăng nhập thất bại.");
                    sendResponse(FTPResponse.R_530_AUTH_FAILED);
                }
                break;

            case "SYST":
                sendResponse("215 UNIX Type: L8");
                break;

            case "NOOP":
                sendResponse("200 NOOP ok.");
                break;

            case "TYPE":
                sendResponse("200 Type set to " + argument);
                break;

            case "REST":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                try {
                    restOffset = Long.parseLong(argument.trim());
                    if (restOffset < 0) restOffset = 0;
                    sendResponse("350 Restarting at " + restOffset + ". Send STORE or RETRIEVE to initiate transfer.");
                } catch (Exception e) {
                    sendResponse("501 Syntax error in parameters or arguments.");
                }
                break;

            case "SITE":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                if (argument != null && argument.toUpperCase().startsWith("CHMOD ")) {
                    String[] parts = argument.split("\\s+", 3);
                    if (parts.length >= 3) {
                        String mode = parts[1];
                        String targetName = parts[2];
                        File f = getFileInCurrentDir(targetName);
                        if (f.exists()) {
                            try {
                                int octal = Integer.parseInt(mode, 8);
                                boolean read = (octal & 0400) != 0;
                                boolean write = (octal & 0200) != 0;
                                boolean exec = (octal & 0100) != 0;
                                f.setReadable(read, false);
                                f.setWritable(write, false);
                                f.setExecutable(exec, false);
                                gui.log("Client [" + clientIp + "] CHMOD " + mode + " trên: " + targetName);
                                sendResponse("200 Permissions changed on " + targetName + " to " + mode);
                            } catch (Exception ex) {
                                sendResponse("200 SITE CHMOD command accepted.");
                            }
                        } else {
                            sendResponse("550 File not found.");
                        }
                    } else {
                        sendResponse("501 Syntax error in SITE CHMOD.");
                    }
                } else {
                    sendResponse("200 SITE command ok.");
                }
                break;

            case "PWD":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                sendResponse(FTPResponse.formatPWD(currentPath));
                break;

            case "CWD":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                if (argument == null || argument.isEmpty()) {
                    sendResponse("550 Failed to change directory.");
                    break;
                }
                String newPath;
                if (argument.equals("/")) {
                    newPath = "/";
                } else if (argument.startsWith("/")) {
                    newPath = argument;
                } else {
                    newPath = currentPath.equals("/")
                            ? "/" + argument
                            : currentPath + "/" + argument;
                }
                newPath = newPath.replaceAll("/+", "/");
                File targetCwd = getAbsoluteFile(newPath);
                if (targetCwd.exists() && targetCwd.isDirectory()) {
                    currentPath = newPath;
                    sendResponse("250 Directory successfully changed to " + currentPath);
                } else {
                    sendResponse("550 Failed to change directory: not found.");
                }
                break;

            case "CDUP":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                if (currentPath.equals("/")) {
                    sendResponse("550 Already at root directory.");
                } else {
                    int lastSlash = currentPath.lastIndexOf('/');
                    currentPath = (lastSlash <= 0) ? "/" : currentPath.substring(0, lastSlash);
                    sendResponse("200 Directory successfully changed.");
                }
                break;

            case "MKD":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                File newDir = getFileInCurrentDir(argument);
                if (newDir.mkdirs()) {
                    gui.log("Client [" + clientIp + "] đã tạo thư mục: " + argument);
                    gui.refreshUserFiles(currentUser);
                    sendResponse("257 \"" + argument + "\" directory created.");
                } else {
                    sendResponse("550 Create directory failed.");
                }
                break;

            case "RMD":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                File dirToDelete = getFileInCurrentDir(argument);
                if (dirToDelete.exists() && dirToDelete.isDirectory() && deleteRecursively(dirToDelete)) {
                    gui.log("Client [" + clientIp + "] đã xóa thư mục: " + argument);
                    gui.refreshUserFiles(currentUser);
                    gui.refreshUsersTable();
                    sendResponse("250 Directory removed.");
                } else {
                    sendResponse("550 Remove directory failed.");
                }
                break;

            case "PASV":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                if (passiveServerSocket != null && !passiveServerSocket.isClosed()) {
                    passiveServerSocket.close();
                }
                passiveServerSocket = new ServerSocket(0); // Lấy cổng ngẫu nhiên
                int pasvPort = passiveServerSocket.getLocalPort();
                int p1 = pasvPort / 256;
                int p2 = pasvPort % 256;
                String serverIp = clientSocket.getLocalAddress().getHostAddress();
                String formattedIp = serverIp.replace('.', ',');
                sendResponse("227 Entering Passive Mode (" + formattedIp + "," + p1 + "," + p2 + ")");
                break;

            case "SIZE":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                File sizeFile = getFileInCurrentDir(argument);
                if (sizeFile.exists() && sizeFile.isFile()) {
                    sendResponse("213 " + sizeFile.length());
                } else {
                    sendResponse("550 File not found.");
                }
                break;

            case "XSHA256":
            case "XMD5":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                if (argument == null || argument.trim().isEmpty()) {
                    sendResponse("501 Syntax error in parameters or arguments.");
                    break;
                }
                File hashTarget = getFileInCurrentDir(argument.trim());
                if (hashTarget.exists() && hashTarget.isFile()) {
                    try {
                        String alg = "XSHA256".equals(command) ? "SHA-256" : "MD5";
                        String hash = fileManager.computeFileChecksum(hashTarget, alg);
                        sendResponse("213 " + hash);
                    } catch (IOException ex) {
                        sendResponse("550 Failed to compute checksum: " + ex.getMessage());
                    }
                } else {
                    sendResponse("550 File not found.");
                }
                break;

            case "LIST":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                sendResponse("150 Opening ASCII mode data connection for file list.");
                try (Socket dataSocket = passiveServerSocket.accept();
                     BufferedWriter dataWriter = new BufferedWriter(new OutputStreamWriter(dataSocket.getOutputStream()))) {
                    File listDir = getAbsoluteFile(currentPath);
                    File[] files = listDir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            dataWriter.write(f.getName() + ";" + f.length() + ";" + f.isDirectory() + ";" + f.lastModified() + "\r\n");
                        }
                    }
                    dataWriter.flush();
                }
                sendResponse("226 Transfer complete.");
                break;

            case "RETR":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                File downloadFile = getFileInCurrentDir(argument);
                if (!downloadFile.exists() || !downloadFile.isFile()) {
                    sendResponse("550 File not found.");
                    restOffset = 0;
                    break;
                }
                long offset = restOffset;
                restOffset = 0;
                sendResponse("150 Opening BINARY mode data connection for " + argument + " (" + downloadFile.length() + " bytes).");
                try (Socket dataSocket = passiveServerSocket.accept();
                     FileInputStream fis = new FileInputStream(downloadFile);
                     OutputStream os = dataSocket.getOutputStream()) {
                    if (offset > 0) {
                        fis.skip(offset);
                    }
                    byte[] buffer = new byte[8192];
                    int len;
                    while ((len = fis.read(buffer)) != -1) {
                        os.write(buffer, 0, len);
                    }
                    os.flush();
                }
                gui.log("Client [" + clientIp + "] đã tải xuống tập tin: " + argument + (offset > 0 ? " (tiếp tục từ byte " + offset + ")" : ""));
                DBConnection.logTransfer(currentUser, clientIp, "DOWNLOAD", argument, downloadFile.length() - offset);
                sendResponse("226 Transfer complete.");
                break;

            case "QUOT":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                long qUsed = fileManager.getUserUsedSpace(currentUser);
                long qLimit = userManager.getUserQuotaBytes(currentUser);
                sendResponse("213 " + qUsed + ";" + qLimit);
                break;

            case "STOR":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                long quotaLimit = userManager.getUserQuotaBytes(currentUser);
                long usedBefore = fileManager.getUserUsedSpace(currentUser);
                if (quotaLimit > 0 && usedBefore >= quotaLimit) {
                    restOffset = 0;
                    gui.log("Client [" + clientIp + "] bị từ chối upload '" + argument + "' do vượt hạn mức Quota (" + usedBefore + "/" + quotaLimit + " bytes).");
                    sendResponse("552 Exceeded storage allocation. Quota limit reached.");
                    break;
                }

                File uploadFile = getFileInCurrentDir(argument);
                if (uploadFile.getParentFile() != null && !uploadFile.getParentFile().exists()) {
                    uploadFile.getParentFile().mkdirs();
                }
                long appendOffset = restOffset;
                restOffset = 0;
                sendResponse("150 Ok to send data.");
                boolean quotaExceeded = false;
                long writtenBytes = 0;
                try (Socket dataSocket = passiveServerSocket.accept();
                     InputStream is = dataSocket.getInputStream();
                     FileOutputStream fos = new FileOutputStream(uploadFile, appendOffset > 0)) {
                    byte[] buffer = new byte[8192];
                    int len;
                    while ((len = is.read(buffer)) != -1) {
                        if (quotaLimit > 0 && (usedBefore + writtenBytes + len) > quotaLimit) {
                            quotaExceeded = true;
                            break;
                        }
                        fos.write(buffer, 0, len);
                        writtenBytes += len;
                    }
                    fos.flush();
                }
                if (quotaExceeded) {
                    if (appendOffset == 0 && uploadFile.exists()) {
                        uploadFile.delete();
                    }
                    gui.log("Client [" + clientIp + "] upload '" + argument + "' bị hủy giữa chừng do vượt hạn mức Quota!");
                    gui.refreshUserFiles(currentUser);
                    gui.refreshUsersTable();
                    sendResponse("552 Requested file action aborted. Exceeded storage allocation.");
                } else {
                    gui.log("Client [" + clientIp + "] đã tải lên tập tin: " + argument + (appendOffset > 0 ? " (tiếp tục từ byte " + appendOffset + ")" : ""));
                    gui.refreshUserFiles(currentUser);
                    gui.refreshUsersTable();
                    DBConnection.logTransfer(currentUser, clientIp, "UPLOAD", argument, uploadFile.length());
                    sendResponse("226 Transfer complete.");
                }
                break;

            case "DELE":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                File fileToDelete = getFileInCurrentDir(argument);
                if (fileToDelete.exists() && fileToDelete.isFile() && fileToDelete.delete()) {
                    gui.log("Client [" + clientIp + "] đã xóa tập tin: " + argument);
                    gui.refreshUserFiles(currentUser);
                    gui.refreshUsersTable();
                    sendResponse("250 File deleted.");
                } else {
                    sendResponse("550 Delete file failed.");
                }
                break;

            case "RNFR":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                File fileToRename = getFileInCurrentDir(argument);
                if (fileToRename.exists()) {
                    renameFromPath = argument;
                    sendResponse("350 Requested file action pending further information.");
                } else {
                    sendResponse("550 File not found.");
                }
                break;

            case "RNTO":
                if (!isLoggedIn) { sendResponse(FTPResponse.R_530_NOT_LOGGED_IN); break; }
                if (renameFromPath == null) {
                    sendResponse("503 Bad sequence of commands.");
                    break;
                }
                File srcFile = getFileInCurrentDir(renameFromPath);
                File destFile = getFileInCurrentDir(argument);
                if (srcFile.renameTo(destFile)) {
                    gui.log("Client [" + clientIp + "] đã đổi tên: " + renameFromPath + " -> " + argument);
                    gui.refreshUserFiles(currentUser);
                    sendResponse("250 File renamed successfully.");
                } else {
                    sendResponse("550 Rename failed.");
                }
                renameFromPath = null;
                break;

            default:
                sendResponse(FTPResponse.R_500_UNKNOWN + ": " + command);
                break;
        }
    }

    private void sendResponse(String response) throws IOException {
        writer.write(response + "\r\n");
        writer.flush();
    }

    private File getAbsoluteFile(String path) {
        File userHome = fileManager.getUserHomeDir(currentUser);
        String relativePath = path;
        while (relativePath.startsWith("/")) {
            relativePath = relativePath.substring(1);
        }
        return relativePath.isEmpty() ? userHome : new File(userHome, relativePath);
    }

    private File getFileInCurrentDir(String argument) {
        File userHome = fileManager.getUserHomeDir(currentUser);

        String relativePath = currentPath;
        while (relativePath.startsWith("/")) {
            relativePath = relativePath.substring(1);
        }

        String cleanArg = argument;
        while (cleanArg.startsWith("/")) {
            cleanArg = cleanArg.substring(1);
        }

        File targetDir = relativePath.isEmpty() ? userHome : new File(userHome, relativePath);
        return new File(targetDir, cleanArg);
    }

    private boolean deleteRecursively(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursively(child)) {
                        return false;
                    }
                }
            }
        }
        return file.delete();
    }

    private void closeSession() {
        try {
            if (passiveServerSocket != null && !passiveServerSocket.isClosed()) passiveServerSocket.close();
            if (clientSocket != null && !clientSocket.isClosed()) clientSocket.close();
        } catch (IOException ignored) {
        } finally {
            if (gui != null) {
                gui.removeClient(clientIp);
                gui.log("Client [" + clientIp + "] đã ngắt kết nối.");
            }
        }
    }
}

