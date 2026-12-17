package server;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

public class ClientSession implements Runnable {
    private static final int CONTROL_TIMEOUT_MS = 300_000; // 5 phút idle timeout
    private static final int DATA_TIMEOUT_MS = 30_000;     // 30 giây timeout kênh dữ liệu

    private Socket clientSocket;
    private final UserManager userManager;
    private final FileManager fileManager;
    private final ServerGUI gui;
    private final String clientIp;
    private final String clientHostOnly;
    private final Server server;
    private final Runnable onSessionEnd;

    private BufferedReader reader;
    private BufferedWriter writer;

    private String pendingUser = null;
    private String currentUser = null;
    private boolean isLoggedIn = false;
    private String currentPath = "/";
    private String renameFromPath = null;
    private long restOffset = 0;

    // FTPS (Explicit TLS)
    private boolean controlTlsEnabled = false;
    private boolean dataChannelProtected = false;

    // Kênh dữ liệu: hỗ trợ cả Passive (PASV) và Active (PORT)
    private ServerSocket passiveServerSocket = null;
    private volatile Socket currentDataSocket = null;
    private volatile boolean abortRequested = false;
    private String activeHost = null;
    private int activePort = -1;
    private boolean useActiveMode = false;

    public ClientSession(Socket socket, UserManager userManager, FileManager fileManager, ServerGUI gui, String clientIp) {
        this(socket, userManager, fileManager, gui, clientIp, null, null);
    }

    public ClientSession(Socket socket, UserManager userManager, FileManager fileManager, ServerGUI gui, String clientIp, Runnable onSessionEnd) {
        this(socket, userManager, fileManager, gui, clientIp, null, onSessionEnd);
    }

    public ClientSession(Socket socket, UserManager userManager, FileManager fileManager, ServerGUI gui, String clientIp, Server server, Runnable onSessionEnd) {
        this.clientSocket = socket;
        this.userManager = userManager;
        this.fileManager = fileManager;
        this.gui = gui;
        this.clientIp = clientIp;
        this.server = server;
        this.clientHostOnly = (clientIp != null && clientIp.contains(":"))
                ? clientIp.substring(0, clientIp.indexOf(':'))
                : clientIp;
        this.onSessionEnd = onSessionEnd;
    }

    @Override
    public void run() {
        try {
            clientSocket.setSoTimeout(CONTROL_TIMEOUT_MS);
            initControlStreams();

            sendResponse(FTPResponse.R_220_WELCOME);

            String line;
            while ((line = reader.readLine()) != null) {
                FTPCommandParser parsed = new FTPCommandParser(line);
                String cmd = parsed.getCommand();
                String arg = parsed.getArgument();

                if ("PASS".equals(cmd)) {
                    gui.log("[Client " + clientIp + "]: PASS ********");
                    gui.updateClientLastCommand(clientIp, "PASS ********");
                } else {
                    gui.log("[Client " + clientIp + "]: " + line);
                    gui.updateClientLastCommand(clientIp, line);
                }

                if ("QUIT".equals(cmd)) {
                    sendResponse(FTPResponse.R_221_GOODBYE);
                    break;
                }

                handleCommand(cmd, arg);
            }
        } catch (SocketTimeoutException e) {
            gui.log("Phiên [" + clientIp + "] hết thời gian chờ (idle timeout).");
        } catch (IOException e) {
            gui.log("Lỗi phiên làm việc [" + clientIp + "]: " + e.getMessage());
        } finally {
            closeSession();
        }
    }

    private void initControlStreams() throws IOException {
        reader = new BufferedReader(new InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(clientSocket.getOutputStream(), StandardCharsets.UTF_8));
    }

    private void handleCommand(String command, String argument) throws IOException {
        if (handleAuthAndTls(command, argument)) return;

        if (!isLoggedIn) {
            sendResponse(FTPResponse.R_530_NOT_LOGGED_IN);
            return;
        }

        if (handleNavigation(command, argument)) return;
        if (handleDataMode(command, argument)) return;
        if (handleDirectoryAndFileOps(command, argument)) return;
        if (handleTransferAndHash(command, argument)) return;

        sendResponse(FTPResponse.R_500_UNKNOWN + ": " + command);
    }

    private boolean handleAuthAndTls(String command, String argument) throws IOException {
        switch (command) {
            case "AUTH":
                if (argument != null && ("TLS".equalsIgnoreCase(argument.trim()) || "SSL".equalsIgnoreCase(argument.trim()))) {
                    try {
                        SSLContext sslCtx = TLSContextFactory.getServerSSLContext();
                        sendResponse("234 Proceed with negotiation.");
                        SSLSocket sslSocket = (SSLSocket) sslCtx.getSocketFactory().createSocket(
                                clientSocket,
                                clientSocket.getInetAddress().getHostAddress(),
                                clientSocket.getPort(),
                                true);
                        sslSocket.setUseClientMode(false);
                        sslSocket.setSoTimeout(CONTROL_TIMEOUT_MS);
                        sslSocket.startHandshake();
                        this.clientSocket = sslSocket;
                        this.controlTlsEnabled = true;
                        initControlStreams();
                        gui.log("[FTPS] Client [" + clientIp + "] đã nâng cấp kênh điều khiển lên TLS (" + sslSocket.getSession().getCipherSuite() + ").");
                    } catch (Exception e) {
                        gui.log("[FTPS LỖI] Không thể nâng cấp TLS cho [" + clientIp + "]: " + e.getMessage());
                        sendResponse("431 Failed to initialize TLS negotiation.");
                    }
                } else {
                    sendResponse("504 Unsupported security mechanism.");
                }
                return true;

            case "PBSZ":
                if (!controlTlsEnabled) {
                    sendResponse("503 AUTH TLS required before PBSZ.");
                } else {
                    sendResponse("200 PBSZ=0");
                }
                return true;

            case "PROT":
                if (!controlTlsEnabled) {
                    sendResponse("503 AUTH TLS required before PROT.");
                } else if (argument != null && "P".equalsIgnoreCase(argument.trim())) {
                    dataChannelProtected = true;
                    sendResponse("200 Protection level set to P");
                } else if (argument != null && "C".equalsIgnoreCase(argument.trim())) {
                    dataChannelProtected = false;
                    sendResponse("200 Protection level set to C");
                } else {
                    sendResponse("536 Unsupported protection level.");
                }
                return true;

            case "USER":
                if (userManager.isLoginLocked(clientHostOnly)) {
                    long sec = userManager.getRemainingLockSeconds(clientHostOnly);
                    sendResponse("421 Tai khoan/IP tam khoa do dang nhap sai qua nhieu lan. Thu lai sau " + sec + "s.");
                    return true;
                }
                if (argument == null || argument.trim().isEmpty()) {
                    sendResponse("501 Vui long nhap ten tai khoan (USER).");
                    return true;
                }
                if (userManager.userExists(argument.trim())) {
                    pendingUser = argument.trim();
                    sendResponse(FTPResponse.R_331_NEED_PASS + pendingUser);
                } else {
                    pendingUser = null;
                    int fails = userManager.recordLoginFailure(clientHostOnly);
                    gui.log("Client [" + clientIp + "] nhap tai khoan khong ton tai: " + argument.trim() + " (Lan " + fails + "/" + UserManager.MAX_FAILED_ATTEMPTS + ")");
                    if (userManager.isLoginLocked(clientHostOnly)) {
                        sendResponse("421 Tai khoan/IP tam khoa do dang nhap sai qua " + UserManager.MAX_FAILED_ATTEMPTS + " lan. Thu lai sau " + (UserManager.LOCK_DURATION_MS / 1000) + "s.");
                    } else {
                        sendResponse("530 Tai khoan khong ton tai (User not found).");
                    }
                }
                return true;

            case "PASS":
                if (userManager.isLoginLocked(clientHostOnly)) {
                    long sec = userManager.getRemainingLockSeconds(clientHostOnly);
                    sendResponse("421 Tai khoan/IP tam khoa do dang nhap sai qua nhieu lan. Thu lai sau " + sec + "s.");
                    return true;
                }
                if (pendingUser == null) {
                    sendResponse("503 Vui long gui ten tai khoan (USER) hop le truoc khi gui mat khau (PASS).");
                    return true;
                }
                if (userManager.authenticate(pendingUser, argument)) {
                    boolean alreadySameUser = isLoggedIn && currentUser != null && currentUser.equalsIgnoreCase(pendingUser);
                    if (!alreadySameUser && server != null) {
                        if (!server.tryAcquireUserSession(pendingUser)) {
                            gui.log("Client [" + clientIp + "] vượt quá giới hạn " + Server.MAX_SESSIONS_PER_USER + " phiên cho tài khoản '" + pendingUser + "'.");
                            sendResponse("421 Too many connections (" + Server.MAX_SESSIONS_PER_USER + " max per user).");
                            pendingUser = null;
                            return true;
                        }
                        if (isLoggedIn && currentUser != null) {
                            server.releaseUserSession(currentUser);
                        }
                    }
                    userManager.recordLoginSuccess(clientHostOnly);
                    currentUser = pendingUser;
                    isLoggedIn = true;
                    pendingUser = null;
                    gui.updateClientUser(clientIp, currentUser);
                    gui.log("Client [" + clientIp + "] đăng nhập thành công tài khoản: " + currentUser
                            + (controlTlsEnabled ? " [FTPS]" : ""));
                    sendResponse(FTPResponse.R_230_LOGGED_IN);
                } else {
                    int fails = userManager.recordLoginFailure(clientHostOnly);
                    int remaining = Math.max(0, UserManager.MAX_FAILED_ATTEMPTS - fails);
                    gui.log("Client [" + clientIp + "] sai mat khau cho tai khoan '" + pendingUser + "' (Lan " + fails + "/" + UserManager.MAX_FAILED_ATTEMPTS + ").");
                    if (userManager.isLoginLocked(clientHostOnly)) {
                        sendResponse("421 Tai khoan/IP tam khoa " + (UserManager.LOCK_DURATION_MS / 1000) + "s do sai mat khau qua " + UserManager.MAX_FAILED_ATTEMPTS + " lan.");
                    } else {
                        sendResponse("530 Sai mat khau (Invalid password). Con " + remaining + " lan thu.");
                    }
                }
                return true;

            case "FEAT":
                sendRaw("211-Features:\r\n"
                        + " UTF8\r\n"
                        + " MLST type*;size*;modify*;perm*;\r\n"
                        + " MLSD\r\n"
                        + " SIZE\r\n"
                        + " MDTM\r\n"
                        + " REST STREAM\r\n"
                        + " AUTH TLS\r\n"
                        + " PBSZ\r\n"
                        + " PROT\r\n"
                        + " XSHA256\r\n"
                        + " XMD5\r\n"
                        + "211 End\r\n");
                return true;

            case "OPTS":
                if (argument != null && argument.toUpperCase().startsWith("UTF8")) {
                    sendResponse("200 UTF8 mode enabled.");
                } else if (argument != null && argument.toUpperCase().startsWith("MLST")) {
                    sendResponse("200 MLST options accepted.");
                } else {
                    sendResponse("501 Option not understood.");
                }
                return true;

            case "SYST":
                sendResponse("215 UNIX Type: L8");
                return true;

            case "NOOP":
                sendResponse("200 NOOP ok.");
                return true;

            case "TYPE":
                sendResponse("200 Type set to " + (argument != null && !argument.isEmpty() ? argument : "I"));
                return true;

            default:
                return false;
        }
    }

    private boolean handleNavigation(String command, String argument) throws IOException {
        switch (command) {
            case "PWD":
                sendResponse(FTPResponse.formatPWD(currentPath));
                return true;

            case "CWD":
                if (argument == null || argument.trim().isEmpty()) {
                    sendResponse("550 Failed to change directory.");
                    return true;
                }
                File targetCwd = resolveSafePath(argument.trim());
                if (targetCwd == null) {
                    gui.log("[CẢNH BÁO BẢO MẬT] Client [" + clientIp + "] cố gắng CWD vượt khỏi thư mục gốc: " + argument);
                    sendResponse("550 Access denied: path traversal is not allowed.");
                    return true;
                }
                if (targetCwd.exists() && targetCwd.isDirectory()) {
                    currentPath = toVirtualPath(targetCwd.toPath());
                    gui.updateClientPath(clientIp, currentPath);
                    sendResponse("250 Directory successfully changed to " + currentPath);
                } else {
                    sendResponse("550 Failed to change directory: not found.");
                }
                return true;

            case "CDUP":
                if ("/".equals(currentPath)) {
                    sendResponse("550 Already at root directory.");
                } else {
                    int lastSlash = currentPath.lastIndexOf('/');
                    currentPath = (lastSlash <= 0) ? "/" : currentPath.substring(0, lastSlash);
                    gui.updateClientPath(clientIp, currentPath);
                    sendResponse("200 Directory successfully changed to " + currentPath);
                }
                return true;

            default:
                return false;
        }
    }

    private boolean handleDataMode(String command, String argument) throws IOException {
        switch (command) {
            case "PASV":
                closePassiveSocket();
                passiveServerSocket = new ServerSocket(0);
                passiveServerSocket.setSoTimeout(DATA_TIMEOUT_MS);
                useActiveMode = false;
                activeHost = null;
                activePort = -1;

                int pasvPort = passiveServerSocket.getLocalPort();
                int p1 = pasvPort / 256;
                int p2 = pasvPort % 256;
                String serverIp = clientSocket.getLocalAddress().getHostAddress().replace('.', ',');
                sendResponse("227 Entering Passive Mode (" + serverIp + "," + p1 + "," + p2 + ")");
                return true;

            case "PORT":
                if (argument == null || argument.trim().isEmpty()) {
                    sendResponse("501 Syntax error in PORT arguments.");
                    return true;
                }
                String[] parts = argument.trim().split(",");
                if (parts.length != 6) {
                    sendResponse("501 Syntax error in PORT arguments.");
                    return true;
                }
                try {
                    int[] nums = new int[6];
                    for (int i = 0; i < 6; i++) {
                        nums[i] = Integer.parseInt(parts[i].trim());
                        if (nums[i] < 0 || nums[i] > 255) {
                            sendResponse("501 Invalid PORT number range.");
                            return true;
                        }
                    }
                    closePassiveSocket();
                    activeHost = nums[0] + "." + nums[1] + "." + nums[2] + "." + nums[3];
                    activePort = nums[4] * 256 + nums[5];
                    useActiveMode = true;
                    sendResponse("200 PORT command successful.");
                } catch (NumberFormatException e) {
                    sendResponse("501 Syntax error in PORT arguments.");
                }
                return true;

            case "REST":
                try {
                    restOffset = Long.parseLong(argument != null ? argument.trim() : "0");
                    if (restOffset < 0) restOffset = 0;
                    sendResponse("350 Restarting at " + restOffset + ". Send STORE or RETRIEVE to initiate transfer.");
                } catch (Exception e) {
                    sendResponse("501 Syntax error in parameters or arguments.");
                }
                return true;

            case "ABOR":
                abortRequested = true;
                closeCurrentDataSocket();
                closePassiveSocket();
                sendResponse("226 Abort command successful.");
                return true;

            default:
                return false;
        }
    }

    private boolean handleDirectoryAndFileOps(String command, String argument) throws IOException {
        switch (command) {
            case "MKD":
                if (!userManager.canWrite(currentUser)) {
                    sendResponse("550 Tu choi quyen: Tai khoan '" + currentUser + "' khong co quyen Ghi (W) de tao thu muc.");
                    return true;
                }
                File newDir = resolveSafePath(argument);
                if (newDir == null) {
                    sendResponse("550 Tu choi truy cap: Duong dan khong hop le (Path traversal).");
                    return true;
                }
                if (newDir.exists()) {
                    sendResponse("550 Thu muc '" + argument + "' da ton tai.");
                } else if (newDir.mkdirs()) {
                    gui.log("Client [" + clientIp + "] đã tạo thư mục: " + argument);
                    gui.refreshUserFiles(currentUser);
                    sendResponse("257 \"" + argument + "\" directory created.");
                } else {
                    sendResponse("550 Khong the tao thu muc '" + argument + "'.");
                }
                return true;

            case "RMD":
                if (!userManager.canDelete(currentUser)) {
                    sendResponse("550 Tu choi quyen: Tai khoan '" + currentUser + "' khong co quyen Xoa (D).");
                    return true;
                }
                File dirToDelete = resolveSafePath(argument);
                if (dirToDelete == null || dirToDelete.equals(getUserRootFile())) {
                    sendResponse("550 Tu choi truy cap: Duong dan khong hop le hoac khong the xoa thu muc goc.");
                    return true;
                }
                if (!dirToDelete.exists() || !dirToDelete.isDirectory()) {
                    sendResponse("550 Khong tim thay thu muc '" + argument + "'.");
                } else if (deleteRecursively(dirToDelete)) {
                    gui.log("Client [" + clientIp + "] đã xóa thư mục: " + argument);
                    gui.refreshUserFiles(currentUser);
                    gui.refreshUsersTable();
                    sendResponse("250 Directory removed.");
                } else {
                    sendResponse("550 Xoa thu muc that bai (co tep dang duoc su dung).");
                }
                return true;

            case "DELE":
                if (!userManager.canDelete(currentUser)) {
                    sendResponse("550 Tu choi quyen: Tai khoan '" + currentUser + "' khong co quyen Xoa (D).");
                    return true;
                }
                File fileToDelete = resolveSafePath(argument);
                if (fileToDelete == null) {
                    sendResponse("550 Tu choi truy cap: Duong dan khong hop le.");
                    return true;
                }
                if (!fileToDelete.exists() || !fileToDelete.isFile()) {
                    sendResponse("550 Khong tim thay tap tin '" + argument + "'.");
                } else if (fileToDelete.delete()) {
                    gui.log("Client [" + clientIp + "] đã xóa tập tin: " + argument);
                    gui.refreshUserFiles(currentUser);
                    gui.refreshUsersTable();
                    sendResponse("250 File deleted.");
                } else {
                    sendResponse("550 Xoa tap tin that bai (tep dang duoc su dung).");
                }
                return true;

            case "RNFR":
                if (!userManager.canWrite(currentUser)) {
                    sendResponse("550 Permission denied. Write access required.");
                    return true;
                }
                File fileToRename = resolveSafePath(argument);
                if (fileToRename == null) {
                    sendResponse("550 Access denied: invalid path.");
                    return true;
                }
                if (fileToRename.exists()) {
                    renameFromPath = argument;
                    sendResponse("350 Requested file action pending further information.");
                } else {
                    sendResponse("550 File not found.");
                }
                return true;

            case "RNTO":
                if (!userManager.canWrite(currentUser)) {
                    sendResponse("550 Permission denied. Write access required.");
                    return true;
                }
                if (renameFromPath == null) {
                    sendResponse("503 Bad sequence of commands.");
                    return true;
                }
                File srcFile = resolveSafePath(renameFromPath);
                File destFile = resolveSafePath(argument);
                renameFromPath = null;
                if (srcFile == null || destFile == null) {
                    sendResponse("550 Access denied: invalid path.");
                    return true;
                }
                if (srcFile.renameTo(destFile)) {
                    gui.log("Client [" + clientIp + "] đã đổi tên: " + srcFile.getName() + " -> " + destFile.getName());
                    gui.refreshUserFiles(currentUser);
                    sendResponse("250 File renamed successfully.");
                } else {
                    sendResponse("550 Rename failed.");
                }
                return true;

            case "SITE":
                if (argument != null && argument.toUpperCase().startsWith("CHMOD ")) {
                    if (!userManager.canWrite(currentUser)) {
                        sendResponse("550 Permission denied. Write access required.");
                        return true;
                    }
                    String[] parts = argument.split("\\s+", 3);
                    if (parts.length >= 3) {
                        String mode = parts[1];
                        String targetName = parts[2];
                        File f = resolveSafePath(targetName);
                        if (f == null) {
                            sendResponse("550 Access denied: invalid path.");
                            return true;
                        }
                        if (f.exists()) {
                            try {
                                int octal = Integer.parseInt(mode, 8);
                                f.setReadable((octal & 0400) != 0, false);
                                f.setWritable((octal & 0200) != 0, false);
                                f.setExecutable((octal & 0100) != 0, false);
                                gui.log("Client [" + clientIp + "] CHMOD " + mode + " trên: " + targetName);
                                sendResponse("200 Permissions changed on " + targetName + " to " + mode);
                            } catch (Exception ex) {
                                sendResponse("501 Invalid permission mode.");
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
                return true;

            default:
                return false;
        }
    }

    private boolean handleTransferAndHash(String command, String argument) throws IOException {
        switch (command) {
            case "SIZE":
                if (!userManager.canRead(currentUser)) {
                    sendResponse("550 Permission denied.");
                    return true;
                }
                File sizeFile = resolveSafePath(argument);
                if (sizeFile == null) {
                    sendResponse("550 Access denied: invalid path.");
                } else if (sizeFile.exists() && sizeFile.isFile()) {
                    sendResponse("213 " + sizeFile.length());
                } else {
                    sendResponse("550 File not found.");
                }
                return true;

            case "MDTM":
                if (!userManager.canRead(currentUser)) {
                    sendResponse("550 Permission denied.");
                    return true;
                }
                File mdtmFile = resolveSafePath(argument);
                if (mdtmFile == null) {
                    sendResponse("550 Access denied: invalid path.");
                } else if (mdtmFile.exists()) {
                    SimpleDateFormat mdtmFmt = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ENGLISH);
                    mdtmFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                    sendResponse("213 " + mdtmFmt.format(new Date(mdtmFile.lastModified())));
                } else {
                    sendResponse("550 File not found.");
                }
                return true;

            case "XSHA256":
            case "XMD5":
                if (!userManager.canRead(currentUser)) {
                    sendResponse("550 Permission denied.");
                    return true;
                }
                if (argument == null || argument.trim().isEmpty()) {
                    sendResponse("501 Syntax error in parameters or arguments.");
                    return true;
                }
                File hashTarget = resolveSafePath(argument.trim());
                if (hashTarget == null) {
                    sendResponse("550 Access denied: invalid path.");
                } else if (hashTarget.exists() && hashTarget.isFile()) {
                    try {
                        String alg = "XSHA256".equals(command) ? "SHA-256" : "MD5";
                        sendResponse("213 " + fileManager.computeFileChecksum(hashTarget, alg));
                    } catch (IOException ex) {
                        sendResponse("550 Failed to compute checksum: " + ex.getMessage());
                    }
                } else {
                    sendResponse("550 File not found.");
                }
                return true;

            case "QUOT":
                long qUsed = fileManager.getUserUsedSpace(currentUser);
                long qLimit = userManager.getUserQuotaBytes(currentUser);
                sendResponse("213 " + qUsed + ";" + qLimit);
                return true;

            case "LIST":
                handleList(argument, false);
                return true;

            case "MLSD":
                handleList(argument, true);
                return true;

            case "RETR":
                handleRetrieve(argument);
                return true;

            case "STOR":
                handleStore(argument);
                return true;

            default:
                return false;
        }
    }

    private void handleList(String argument, boolean mlsdFormat) throws IOException {
        if (!userManager.canRead(currentUser)) {
            sendResponse("550 Permission denied.");
            return;
        }
        if (!hasDataChannelReady()) {
            sendResponse("425 Use PASV or PORT first.");
            return;
        }
        File listDir = (argument != null && !argument.trim().isEmpty() && !argument.trim().startsWith("-"))
                ? resolveSafePath(argument.trim())
                : resolveSafePath(currentPath);
        if (listDir == null) {
            sendResponse("550 Access denied: invalid path.");
            return;
        }

        abortRequested = false;
        sendResponse(mlsdFormat
                ? "150 Opening ASCII mode data connection for MLSD."
                : "150 Opening ASCII mode data connection for file list.");
        try (Socket dataSocket = openDataSocket()) {
            currentDataSocket = dataSocket;
            BufferedWriter dataWriter = new BufferedWriter(new OutputStreamWriter(dataSocket.getOutputStream(), StandardCharsets.UTF_8));
            File[] files = listDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    dataWriter.write(mlsdFormat ? formatMlsdEntry(f) : formatUnixListEntry(f));
                }
            }
            dataWriter.flush();
            // Đóng chiều gửi trước (TLS 1.3 gửi close_notify sạch sẽ, tránh alert user_canceled trên FileZilla)
            shutdownDataOutput(dataSocket);
            sendResponse("226 Transfer complete.");
        } catch (SocketTimeoutException e) {
            sendResponse("425 Data connection timed out.");
        } catch (IOException e) {
            sendResponse("426 Connection closed; transfer aborted.");
        } finally {
            currentDataSocket = null;
            closePassiveSocket();
        }
    }

    private void handleRetrieve(String argument) throws IOException {
        if (!userManager.canRead(currentUser)) {
            restOffset = 0;
            sendResponse("550 Permission denied. Read access required.");
            return;
        }
        if (!hasDataChannelReady()) {
            restOffset = 0;
            sendResponse("425 Use PASV or PORT first.");
            return;
        }
        File downloadFile = resolveSafePath(argument);
        if (downloadFile == null) {
            restOffset = 0;
            gui.log("[CẢNH BÁO BẢO MẬT] Client [" + clientIp + "] cố gắng RETR vượt quyền: " + argument);
            sendResponse("550 Access denied: invalid path.");
            return;
        }
        if (!downloadFile.exists() || !downloadFile.isFile()) {
            restOffset = 0;
            sendResponse("550 File not found.");
            return;
        }

        abortRequested = false;
        long offset = restOffset;
        restOffset = 0;
        sendResponse("150 Opening BINARY mode data connection for " + downloadFile.getName() + " (" + downloadFile.length() + " bytes).");

        try (Socket dataSocket = openDataSocket();
             FileInputStream fis = new FileInputStream(downloadFile)) {
            currentDataSocket = dataSocket;
            OutputStream os = dataSocket.getOutputStream();
            if (offset > 0) {
                long skipped = 0;
                while (skipped < offset) {
                    long s = fis.skip(offset - skipped);
                    if (s <= 0) break;
                    skipped += s;
                }
            }
            byte[] buffer = new byte[8192];
            int len;
            long sentTotal = 0;
            while (!abortRequested && (len = fis.read(buffer)) != -1) {
                os.write(buffer, 0, len);
                sentTotal += len;
            }
            os.flush();
            shutdownDataOutput(dataSocket);
            if (abortRequested) {
                sendResponse("426 Connection closed; transfer aborted.");
            } else {
                gui.addClientBytes(clientIp, sentTotal, 0);
                gui.log("Client [" + clientIp + "] đã tải xuống tập tin: " + argument + (offset > 0 ? " (tiếp tục từ byte " + offset + ")" : ""));
                DBConnection.logTransfer(currentUser, clientIp, "DOWNLOAD", argument, Math.max(0, downloadFile.length() - offset));
                sendResponse("226 Transfer complete.");
            }
        } catch (SocketTimeoutException e) {
            sendResponse("425 Data connection timed out.");
        } catch (IOException e) {
            sendResponse("426 Connection closed; transfer aborted.");
        } finally {
            currentDataSocket = null;
            closePassiveSocket();
        }
    }

    private void handleStore(String argument) throws IOException {
        if (!userManager.canWrite(currentUser)) {
            restOffset = 0;
            gui.log("[CẢNH BÁO] Tài khoản [" + currentUser + "] bị từ chối upload (thiếu quyền W): " + argument);
            sendResponse("550 Tu choi quyen: Tai khoan '" + currentUser + "' chi co quyen '" + userManager.getUserPermissions(currentUser) + "', khong the tai len (Write).");
            return;
        }
        if (!hasDataChannelReady()) {
            restOffset = 0;
            sendResponse("425 Chua mo kenh du lieu (Hay goi PASV hoac PORT truoc).");
            return;
        }
        File uploadFile = resolveSafePath(argument);
        if (uploadFile == null) {
            restOffset = 0;
            gui.log("[CẢNH BÁO BẢO MẬT] Client [" + clientIp + "] cố gắng STOR vượt quyền: " + argument);
            sendResponse("550 Tu choi truy cap: Duong dan vuot ngoai thu muc duoc phep.");
            return;
        }

        long quotaLimit = userManager.getUserQuotaBytes(currentUser);
        long usedBefore = fileManager.getUserUsedSpace(currentUser);
        if (quotaLimit > 0 && usedBefore >= quotaLimit) {
            restOffset = 0;
            gui.log("Client [" + clientIp + "] bị từ chối upload '" + argument + "' do vượt hạn mức Quota (" + usedBefore + "/" + quotaLimit + " bytes).");
            sendResponse("552 Vuot han muc dung luong (Quota): Da dung "
                    + client.model.FTPFile.formatSize(usedBefore) + " / Toi da "
                    + client.model.FTPFile.formatSize(quotaLimit) + ".");
            return;
        }

        if (uploadFile.getParentFile() != null && !uploadFile.getParentFile().exists()) {
            uploadFile.getParentFile().mkdirs();
        }

        abortRequested = false;
        long appendOffset = restOffset;
        restOffset = 0;
        sendResponse("150 Ok to send data.");

        boolean quotaExceeded = false;
        long writtenBytes = 0;
        try (Socket dataSocket = openDataSocket();
             InputStream is = dataSocket.getInputStream();
             FileOutputStream fos = new FileOutputStream(uploadFile, appendOffset > 0)) {
            currentDataSocket = dataSocket;
            byte[] buffer = new byte[8192];
            int len;
            while (!abortRequested && (len = is.read(buffer)) != -1) {
                if (quotaLimit > 0 && (usedBefore + writtenBytes + len) > quotaLimit) {
                    quotaExceeded = true;
                    break;
                }
                fos.write(buffer, 0, len);
                writtenBytes += len;
            }
            fos.flush();
        } catch (SocketTimeoutException e) {
            closePassiveSocket();
            sendResponse("425 Data connection timed out.");
            return;
        } finally {
            currentDataSocket = null;
            closePassiveSocket();
        }

        if (quotaExceeded) {
            if (appendOffset == 0 && uploadFile.exists()) {
                uploadFile.delete();
            }
            gui.log("Client [" + clientIp + "] upload '" + argument + "' bị hủy giữa chừng do vượt hạn mức Quota!");
            gui.refreshUserFiles(currentUser);
            gui.refreshUsersTable();
            sendResponse("552 Da huy tai len: Tap tin vuot qua han muc dung luong (Quota toi da "
                    + client.model.FTPFile.formatSize(quotaLimit) + ").");
        } else if (abortRequested) {
            sendResponse("426 Transfer aborted by client.");
        } else {
            gui.addClientBytes(clientIp, 0, writtenBytes);
            gui.log("Client [" + clientIp + "] đã tải lên tập tin: " + argument + (appendOffset > 0 ? " (tiếp tục từ byte " + appendOffset + ")" : ""));
            gui.refreshUserFiles(currentUser);
            gui.refreshUsersTable();
            DBConnection.logTransfer(currentUser, clientIp, "UPLOAD", argument, uploadFile.length());
            sendResponse("226 Transfer complete.");
        }
    }

    private boolean hasDataChannelReady() {
        if (useActiveMode) {
            return activeHost != null && activePort > 0;
        }
        return passiveServerSocket != null && !passiveServerSocket.isClosed();
    }

    private Socket openDataSocket() throws IOException {
        Socket rawSocket;
        if (useActiveMode) {
            rawSocket = new Socket();
            rawSocket.connect(new InetSocketAddress(activeHost, activePort), DATA_TIMEOUT_MS);
            rawSocket.setSoTimeout(DATA_TIMEOUT_MS);
            activeHost = null;
            activePort = -1;
            useActiveMode = false;
        } else {
            if (passiveServerSocket == null || passiveServerSocket.isClosed()) {
                throw new IOException("425 Passive socket is not open.");
            }
            rawSocket = passiveServerSocket.accept();
            rawSocket.setSoTimeout(DATA_TIMEOUT_MS);
        }

        if (dataChannelProtected) {
            try {
                SSLContext sslCtx = TLSContextFactory.getServerSSLContext();
                SSLSocket sslData = (SSLSocket) sslCtx.getSocketFactory().createSocket(
                        rawSocket,
                        rawSocket.getInetAddress().getHostAddress(),
                        rawSocket.getPort(),
                        true);
                sslData.setUseClientMode(false);
                sslData.setSoTimeout(DATA_TIMEOUT_MS);
                sslData.startHandshake();
                return sslData;
            } catch (Exception e) {
                try { rawSocket.close(); } catch (IOException ignored) {}
                throw new IOException("TLS handshake failed on data channel: " + e.getMessage(), e);
            }
        }
        return rawSocket;
    }

    private void shutdownDataOutput(Socket dataSocket) {
        if (dataSocket != null && !dataSocket.isClosed() && !dataSocket.isOutputShutdown()) {
            try {
                dataSocket.shutdownOutput();
            } catch (IOException | UnsupportedOperationException ignored) {}
        }
    }

    private void closeCurrentDataSocket() {
        Socket ds = currentDataSocket;
        if (ds != null && !ds.isClosed()) {
            try { ds.close(); } catch (IOException ignored) {}
        }
    }

    private void closePassiveSocket() {
        if (passiveServerSocket != null && !passiveServerSocket.isClosed()) {
            try {
                passiveServerSocket.close();
            } catch (IOException ignored) {}
        }
        passiveServerSocket = null;
    }

    private File getUserRootFile() {
        return fileManager.getUserHomeDir(currentUser).toPath().toAbsolutePath().normalize().toFile();
    }

    private File resolveSafePath(String inputPath) {
        return resolveSafeUserPath(fileManager.getUserHomeDir(currentUser), currentPath, inputPath);
    }

    /**
     * Chuẩn hóa và kiểm tra Path Traversal: luôn đảm bảo đường dẫn nằm trong thư mục gốc của user.
     */
    public static File resolveSafeUserPath(File userHomeDir, String currentVirtualPath, String inputPath) {
        if (userHomeDir == null || inputPath == null || inputPath.trim().isEmpty()) {
            return null;
        }
        Path rootPath = userHomeDir.toPath().toAbsolutePath().normalize();
        String normalizedInput = inputPath.trim().replace('\\', '/');
        String baseVirtual = (currentVirtualPath == null || currentVirtualPath.isEmpty()) ? "/" : currentVirtualPath;

        String virtualTarget;
        if (normalizedInput.startsWith("/")) {
            virtualTarget = normalizedInput;
        } else {
            virtualTarget = "/".equals(baseVirtual)
                    ? "/" + normalizedInput
                    : baseVirtual + "/" + normalizedInput;
        }

        while (virtualTarget.startsWith("/")) {
            virtualTarget = virtualTarget.substring(1);
        }

        Path resolved = virtualTarget.isEmpty() ? rootPath : rootPath.resolve(virtualTarget).normalize();
        if (!resolved.startsWith(rootPath)) {
            return null;
        }
        return resolved.toFile();
    }

    private String toVirtualPath(Path resolved) {
        Path rootPath = fileManager.getUserHomeDir(currentUser).toPath().toAbsolutePath().normalize();
        Path rel = rootPath.relativize(resolved.toAbsolutePath().normalize());
        String s = rel.toString().replace('\\', '/');
        return s.isEmpty() ? "/" : "/" + s;
    }

    private String formatUnixListEntry(File f) {
        String perms = (f.isDirectory() ? "d" : "-")
                + (f.canRead() ? "r" : "-")
                + (f.canWrite() ? "w" : "-")
                + (f.canExecute() ? "x" : "-")
                + "r-xr-x";

        Calendar fileCal = Calendar.getInstance();
        fileCal.setTimeInMillis(f.lastModified());
        Calendar nowCal = Calendar.getInstance();

        SimpleDateFormat sdf = (fileCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR))
                ? new SimpleDateFormat("MMM dd HH:mm", Locale.ENGLISH)
                : new SimpleDateFormat("MMM dd  yyyy", Locale.ENGLISH);

        long size = f.isDirectory() ? 0L : f.length();
        return String.format(Locale.ENGLISH, "%s 1 owner group %12d %s %s\r\n",
                perms, size, sdf.format(new Date(f.lastModified())), f.getName());
    }

    private String formatMlsdEntry(File f) {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ENGLISH);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        String modify = sdf.format(new Date(f.lastModified()));
        String perms = userManager.getUserPermissions(currentUser);
        if (f.isDirectory()) {
            String dirPerm = perms.contains("W") ? "elcmp" : "el";
            return "type=dir;modify=" + modify + ";perm=" + dirPerm + "; " + f.getName() + "\r\n";
        } else {
            String filePerm = perms.contains("W") ? "rwadf" : "r";
            return "type=file;size=" + f.length() + ";modify=" + modify + ";perm=" + filePerm + "; " + f.getName() + "\r\n";
        }
    }

    private void sendResponse(String response) throws IOException {
        writer.write(response + "\r\n");
        writer.flush();
    }

    private void sendRaw(String rawMultiLine) throws IOException {
        writer.write(rawMultiLine);
        writer.flush();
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

    public void forceDisconnect(String message) {
        try {
            if (writer != null && message != null) {
                writer.write(message + "\r\n");
                writer.flush();
            }
        } catch (IOException ignored) {
        } finally {
            closeCurrentDataSocket();
            closePassiveSocket();
            try {
                if (clientSocket != null && !clientSocket.isClosed()) {
                    clientSocket.close();
                }
            } catch (IOException ignored) {}
        }
    }

    private void closeSession() {
        try {
            closeCurrentDataSocket();
            closePassiveSocket();
            if (clientSocket != null && !clientSocket.isClosed()) clientSocket.close();
        } catch (IOException ignored) {
        } finally {
            if (server != null && currentUser != null) {
                server.releaseUserSession(currentUser);
                currentUser = null;
                isLoggedIn = false;
            }
            if (onSessionEnd != null) {
                onSessionEnd.run();
            }
            if (gui != null) {
                gui.removeClient(clientIp);
                gui.log("Client [" + clientIp + "] đã ngắt kết nối.");
            }
        }
    }
}
