package client.service;

import client.model.FTPFile;
import client.model.TransferStatus;
import client.model.TransferTask;
import client.network.FTPCommand;
import client.network.FTPConnection;
import client.network.FTPErrorExplainer;
import client.network.FTPResponse;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class FileTransferService {
    private static final Pattern PASV_PATTERN = Pattern.compile("\\((\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)\\)");
    private static final Pattern UNIX_LIST_PATTERN = Pattern.compile(
            "^([d\\-l])[rwx\\-]{9}\\s+\\d+\\s+\\S+\\s+\\S+\\s+(\\d+)\\s+([A-Za-z]{3}\\s+\\d{1,2}\\s+(?:\\d{2}:\\d{2}|\\d{4}))\\s+(.+)$"
    );

    private final FTPConnection connection;
    private boolean activeMode = false;

    public FileTransferService(FTPConnection connection) {
        this.connection = connection;
    }

    public boolean isActiveMode() {
        return activeMode;
    }

    public void setActiveMode(boolean activeMode) {
        this.activeMode = activeMode;
    }

    /**
     * Mở kênh dữ liệu theo Passive (PASV) hoặc Active (PORT), tự động bọc TLS nếu FTPS bật.
     * Phải được gọi bên trong khối synchronized (connection).
     */
    private DataChannel openDataChannel(String transferCmd, String arg) throws IOException {
        if (activeMode) {
            ServerSocket activeServer = new ServerSocket(0);
            activeServer.setSoTimeout(30000);
            int port = activeServer.getLocalPort();
            String localIp = connection.getLocalHostAddress().replace('.', ',');
            String portArg = localIp + "," + (port / 256) + "," + (port % 256);

            FTPResponse portResp = connection.sendCommand(FTPCommand.PORT, portArg);
            if (!portResp.isSuccess()) {
                activeServer.close();
                throw new IOException("Không thể bật chế độ PORT: " + portResp.getMessage());
            }

            FTPResponse initResp = connection.sendCommand(transferCmd, arg);
            if (!initResp.isPreliminary()) {
                activeServer.close();
                return new DataChannel(null, initResp);
            }
            Socket rawSocket = activeServer.accept();
            activeServer.close();
            rawSocket.setSoTimeout(30000);
            Socket dataSocket = connection.wrapDataSocketIfProtected(
                    rawSocket, rawSocket.getInetAddress().getHostAddress(), rawSocket.getPort());
            return new DataChannel(dataSocket, initResp);
        } else {
            FTPResponse pasvResp = connection.sendCommand(FTPCommand.PASV, null);
            if (!pasvResp.isSuccess()) {
                throw new IOException("Không thể bật chế độ PASV: " + pasvResp.getMessage());
            }

            Matcher matcher = PASV_PATTERN.matcher(pasvResp.getMessage());
            if (!matcher.find()) {
                throw new IOException("Định dạng phản hồi PASV không hợp lệ: " + pasvResp.getMessage());
            }

            String host = matcher.group(1) + "." + matcher.group(2) + "." + matcher.group(3) + "." + matcher.group(4);
            int port = Integer.parseInt(matcher.group(5)) * 256 + Integer.parseInt(matcher.group(6));

            Socket rawSocket = new Socket(host, port);
            rawSocket.setSoTimeout(30000);

            FTPResponse initResp = connection.sendCommand(transferCmd, arg);
            if (!initResp.isPreliminary()) {
                rawSocket.close();
                return new DataChannel(null, initResp);
            }
            Socket dataSocket = connection.wrapDataSocketIfProtected(rawSocket, host, port);
            return new DataChannel(dataSocket, initResp);
        }
    }

    private static class DataChannel {
        final Socket socket;
        final FTPResponse initResponse;

        DataChannel(Socket socket, FTPResponse initResponse) {
            this.socket = socket;
            this.initResponse = initResponse;
        }
    }

    public void setBinaryMode() throws IOException {
        synchronized (connection) {
            connection.sendCommand(FTPCommand.TYPE, "I");
        }
    }

    public long getRemoteFileSize(String remoteFileName) {
        synchronized (connection) {
            try {
                FTPResponse res = connection.sendCommand(FTPCommand.SIZE, remoteFileName);
                if (res.getCode() == 213 && res.getMessage() != null) {
                    return Long.parseLong(res.getMessage().trim());
                }
            } catch (Exception ignored) {}
            return -1;
        }
    }

    public String getRemoteSha256(String remoteFileName) {
        synchronized (connection) {
            try {
                FTPResponse res = connection.sendCommand(FTPCommand.XSHA256, remoteFileName);
                if (res.getCode() == 213 && res.getMessage() != null) {
                    return res.getMessage().trim();
                }
            } catch (Exception ignored) {}
            return null;
        }
    }

    private boolean verifyIntegrity(TransferTask task, String remoteFileName) {
        try {
            task.setIntegrityStatus("Dang kiem tra...");
            String localHash = ChecksumUtil.computeSHA256(task.getLocalFile());
            String remoteHash = getRemoteSha256(remoteFileName);

            if (remoteHash == null || remoteHash.isEmpty()) {
                task.setChecksum(localHash);
                task.setIntegrityStatus("Bo qua (Server cu)");
                return true;
            }

            if (localHash.equalsIgnoreCase(remoteHash)) {
                task.setChecksum(localHash);
                task.setIntegrityStatus("Khop (SHA-256)");
                return true;
            } else {
                task.setChecksum(localHash);
                task.setIntegrityStatus("LOI: Sai lech!");
                task.setErrorMessage("Kiểm tra toàn vẹn SHA-256 thất bại (Local != Remote).");
                return false;
            }
        } catch (Exception e) {
            task.setIntegrityStatus("Loi kiem tra");
            return true;
        }
    }

    public List<FTPFile> listFiles() throws IOException {
        synchronized (connection) {
            boolean useMlsd = connection.isSupportsMlsd();
            DataChannel dc = openDataChannel(useMlsd ? FTPCommand.MLSD : FTPCommand.LIST, null);
            if (dc.socket == null && useMlsd) {
                dc = openDataChannel(FTPCommand.LIST, null);
                useMlsd = false;
            }
            if (dc.socket == null) {
                throw new IOException("LIST/MLSD thất bại: " + dc.initResponse.getMessage());
            }

            List<FTPFile> fileList = new ArrayList<>();
            try (BufferedReader dataReader = new BufferedReader(
                    new InputStreamReader(dc.socket.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = dataReader.readLine()) != null) {
                    FTPFile parsed = useMlsd ? parseMlsdLine(line) : parseListLine(line);
                    if (parsed == null && useMlsd) {
                        parsed = parseListLine(line);
                    }
                    if (parsed != null) {
                        fileList.add(parsed);
                    }
                }
            } finally {
                dc.socket.close();
            }

            connection.readResponse();
            return fileList;
        }
    }

    private FTPFile parseMlsdLine(String line) {
        if (line == null || line.trim().isEmpty()) return null;
        int spaceIdx = line.indexOf(' ');
        if (spaceIdx <= 0 || spaceIdx >= line.length() - 1) return null;

        String factsStr = line.substring(0, spaceIdx);
        String name = line.substring(spaceIdx + 1);
        if (".".equals(name) || "..".equals(name)) return null;

        boolean isDir = false;
        long size = 0L;
        long lastMod = 0L;

        String[] facts = factsStr.split(";");
        for (String fact : facts) {
            int eq = fact.indexOf('=');
            if (eq <= 0) continue;
            String k = fact.substring(0, eq).trim().toLowerCase(Locale.ENGLISH);
            String v = fact.substring(eq + 1).trim();
            switch (k) {
                case "type" -> {
                    if ("dir".equalsIgnoreCase(v) || "cdir".equalsIgnoreCase(v) || "pdir".equalsIgnoreCase(v)) {
                        if (!"dir".equalsIgnoreCase(v)) return null;
                        isDir = true;
                    }
                }
                case "size" -> {
                    try { size = Long.parseLong(v); } catch (NumberFormatException ignored) {}
                }
                case "modify" -> lastMod = parseMlsdDate(v);
            }
        }
        return new FTPFile(name, size, isDir, lastMod);
    }

    private long parseMlsdDate(String val) {
        try {
            String clean = val.length() >= 14 ? val.substring(0, 14) : val;
            SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ENGLISH);
            sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
            return sdf.parse(clean).getTime();
        } catch (Exception e) {
            return 0L;
        }
    }

    private FTPFile parseListLine(String line) {
        if (line == null || line.trim().isEmpty()) return null;

        Matcher m = UNIX_LIST_PATTERN.matcher(line.trim());
        if (m.matches()) {
            boolean isDir = "d".equals(m.group(1));
            long size = 0L;
            try { size = Long.parseLong(m.group(2)); } catch (NumberFormatException ignored) {}
            long lastMod = parseUnixDate(m.group(3));
            String name = m.group(4);
            if (".".equals(name) || "..".equals(name)) return null;
            return new FTPFile(name, size, isDir, lastMod);
        }

        int lastSemi = line.lastIndexOf(';');
        if (lastSemi > 0) {
            try {
                int thirdSemi = lastSemi;
                int secondSemi = line.lastIndexOf(';', thirdSemi - 1);
                int firstSemi = line.lastIndexOf(';', secondSemi - 1);
                if (firstSemi > 0 && secondSemi > firstSemi) {
                    String name = line.substring(0, firstSemi);
                    long size = Long.parseLong(line.substring(firstSemi + 1, secondSemi));
                    boolean isDir = Boolean.parseBoolean(line.substring(secondSemi + 1, thirdSemi));
                    long lastMod = Long.parseLong(line.substring(thirdSemi + 1));
                    return new FTPFile(name, size, isDir, lastMod);
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private long parseUnixDate(String datePart) {
        try {
            String normalized = datePart.trim().replaceAll("\\s+", " ");
            if (normalized.contains(":")) {
                SimpleDateFormat sdf = new SimpleDateFormat("MMM dd HH:mm yyyy", Locale.ENGLISH);
                int year = Calendar.getInstance().get(Calendar.YEAR);
                Date d = sdf.parse(normalized + " " + year);
                return d.getTime();
            } else {
                SimpleDateFormat sdf = new SimpleDateFormat("MMM dd yyyy", Locale.ENGLISH);
                return sdf.parse(normalized).getTime();
            }
        } catch (Exception e) {
            return 0L;
        }
    }

    public boolean downloadFile(String remoteFileName, File localDestination) throws IOException {
        synchronized (connection) {
            setBinaryMode();
            DataChannel dc = openDataChannel(FTPCommand.RETR, remoteFileName);
            if (dc.socket == null) {
                return false;
            }

            try (InputStream in = dc.socket.getInputStream();
                 FileOutputStream out = new FileOutputStream(localDestination)) {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = in.read(buffer)) != -1) {
                    out.write(buffer, 0, bytesRead);
                }
                out.flush();
            } finally {
                dc.socket.close();
            }

            FTPResponse finalResponse = connection.readResponse();
            return finalResponse.isSuccess();
        }
    }

    public boolean uploadFile(File localFile, String remoteFileName) throws IOException {
        if (!localFile.exists()) {
            throw new FileNotFoundException("File nguồn không tồn tại: " + localFile.getAbsolutePath());
        }
        synchronized (connection) {
            setBinaryMode();
            DataChannel dc = openDataChannel(FTPCommand.STOR, remoteFileName);
            if (dc.socket == null) {
                return false;
            }

            try (FileInputStream in = new FileInputStream(localFile);
                 OutputStream out = dc.socket.getOutputStream()) {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = in.read(buffer)) != -1) {
                    out.write(buffer, 0, bytesRead);
                }
                out.flush();
            } finally {
                dc.socket.close();
            }

            FTPResponse finalResponse = connection.readResponse();
            return finalResponse.isSuccess();
        }
    }

    public boolean uploadFileWithProgress(TransferTask task) throws IOException {
        String remoteFileName = task.getRemoteFileName();
        task.setStatus(TransferStatus.IN_PROGRESS);
        File localFile = task.getLocalFile();
        task.setTotalBytes(localFile.length());

        synchronized (connection) {
            setBinaryMode();

            if (task.getResumeOffset() > 0) {
                FTPResponse restResp = connection.sendCommand(FTPCommand.REST, String.valueOf(task.getResumeOffset()));
                if (restResp.getCode() != 350) {
                    task.setResumeOffset(0);
                }
            }

            DataChannel dc = openDataChannel(FTPCommand.STOR, remoteFileName);
            if (dc.socket == null) {
                task.setErrorMessage(FTPErrorExplainer.explain(dc.initResponse));
                task.setStatus(TransferStatus.FAILED);
                return false;
            }

            long startTime = System.currentTimeMillis();
            long totalRead = task.getResumeOffset();
            boolean stoppedByUser = false;
            IOException streamError = null;

            try (FileInputStream in = new FileInputStream(localFile);
                 OutputStream out = dc.socket.getOutputStream()) {

                if (task.getResumeOffset() > 0) {
                    long skipped = 0;
                    while (skipped < task.getResumeOffset()) {
                        long s = in.skip(task.getResumeOffset() - skipped);
                        if (s <= 0) break;
                        skipped += s;
                    }
                }

                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = in.read(buffer)) != -1) {
                    if (task.getStatus() == TransferStatus.PAUSED || task.getStatus() == TransferStatus.CANCELLED) {
                        stoppedByUser = true;
                        break;
                    }

                    out.write(buffer, 0, bytesRead);
                    totalRead += bytesRead;

                    long elapsedTime = System.currentTimeMillis() - startTime;
                    double speed = elapsedTime > 0 ? ((totalRead - task.getResumeOffset()) * 1000.0 / elapsedTime) : 0;
                    task.updateProgress(totalRead, speed);
                }
                out.flush();
            } catch (IOException ex) {
                streamError = ex;
            } finally {
                dc.socket.close();
            }

            if (stoppedByUser) {
                sendAbortAndDrain();
                return false;
            }

            // Nếu ghi socket bị ngắt giữa chừng (vd: Server đóng data socket do vượt Quota 552), đọc phản hồi từ Server để lấy mã lỗi chính xác
            if (streamError != null) {
                try {
                    FTPResponse serverErr = connection.readResponse();
                    if (serverErr != null && !serverErr.isSuccess()) {
                        task.setErrorMessage(FTPErrorExplainer.explain(serverErr));
                        task.setStatus(TransferStatus.FAILED);
                        return false;
                    }
                } catch (Exception ignored) {}
                throw streamError;
            }

            FTPResponse response = connection.readResponse();
            if (response.isSuccess()) {
                if (verifyIntegrity(task, remoteFileName)) {
                    task.setStatus(TransferStatus.COMPLETED);
                    return true;
                } else {
                    task.setStatus(TransferStatus.FAILED);
                    return false;
                }
            } else {
                task.setErrorMessage(FTPErrorExplainer.explain(response));
                task.setStatus(TransferStatus.FAILED);
                return false;
            }
        }
    }

    public boolean downloadFileWithProgress(TransferTask task) throws IOException {
        String remoteFileName = task.getRemoteFileName();
        task.setStatus(TransferStatus.IN_PROGRESS);

        synchronized (connection) {
            setBinaryMode();

            long remoteSize = getRemoteFileSize(remoteFileName);
            if (remoteSize > 0) {
                task.setTotalBytes(remoteSize);
            }

            if (task.getResumeOffset() > 0) {
                FTPResponse restResp = connection.sendCommand(FTPCommand.REST, String.valueOf(task.getResumeOffset()));
                if (restResp.getCode() != 350) {
                    task.setResumeOffset(0);
                }
            }

            DataChannel dc = openDataChannel(FTPCommand.RETR, remoteFileName);
            if (dc.socket == null) {
                task.setErrorMessage(FTPErrorExplainer.explain(dc.initResponse));
                task.setStatus(TransferStatus.FAILED);
                return false;
            }

            long startTime = System.currentTimeMillis();
            long totalRead = task.getResumeOffset();
            boolean stoppedByUser = false;

            try (InputStream in = dc.socket.getInputStream();
                 FileOutputStream out = new FileOutputStream(task.getLocalFile(), task.getResumeOffset() > 0)) {

                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = in.read(buffer)) != -1) {
                    if (task.getStatus() == TransferStatus.PAUSED || task.getStatus() == TransferStatus.CANCELLED) {
                        stoppedByUser = true;
                        break;
                    }

                    out.write(buffer, 0, bytesRead);
                    totalRead += bytesRead;

                    long elapsedTime = System.currentTimeMillis() - startTime;
                    double speed = elapsedTime > 0 ? ((totalRead - task.getResumeOffset()) * 1000.0 / elapsedTime) : 0;
                    task.updateProgress(totalRead, speed);
                }
                out.flush();
            } finally {
                dc.socket.close();
            }

            if (stoppedByUser) {
                sendAbortAndDrain();
                return false;
            }

            FTPResponse response = connection.readResponse();
            if (response.isSuccess()) {
                if (verifyIntegrity(task, remoteFileName)) {
                    task.setStatus(TransferStatus.COMPLETED);
                    return true;
                } else {
                    task.setStatus(TransferStatus.FAILED);
                    return false;
                }
            } else {
                task.setErrorMessage(FTPErrorExplainer.explain(response));
                task.setStatus(TransferStatus.FAILED);
                return false;
            }
        }
    }

    private void sendAbortAndDrain() {
        try {
            connection.readResponse(); // Đọc phản hồi 226/426 của luồng data vừa đóng
        } catch (Exception ignored) {}
        try {
            connection.sendCommand(FTPCommand.ABOR, null);
        } catch (Exception ignored) {}
    }
}
