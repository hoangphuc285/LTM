package client.network;

import javax.net.ssl.*;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.function.Consumer;

public class FTPConnection {
    private Socket controlSocket;
    private BufferedReader reader;
    private BufferedWriter writer;
    private boolean connected = false;
    private boolean tlsEnabled = false;
    private boolean dataProtectionEnabled = false;
    private boolean supportsMlsd = false;
    private SSLContext clientSslContext;

    private Consumer<String> logListener;
    private Consumer<String> disconnectListener;

    public void setLogListener(Consumer<String> logListener) {
        this.logListener = logListener;
    }

    public void setDisconnectListener(Consumer<String> disconnectListener) {
        this.disconnectListener = disconnectListener;
    }

    private void log(String message) {
        if (logListener != null) {
            logListener.accept(message);
        }
    }

    public synchronized FTPResponse connect(String host, int port) throws IOException {
        log("Trạng thái: Đang kết nối tới " + host + ":" + port + " ...");
        controlSocket = new Socket(host, port);
        controlSocket.setSoTimeout(15000);
        initStreams();
        connected = true;
        tlsEnabled = false;
        dataProtectionEnabled = false;
        supportsMlsd = false;

        FTPResponse welcome = readResponse();
        log("Trạng thái: Kết nối thành công, đang chờ phản hồi từ máy chủ.");
        return welcome;
    }

    private void initStreams() throws IOException {
        reader = new BufferedReader(new InputStreamReader(controlSocket.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(controlSocket.getOutputStream(), StandardCharsets.UTF_8));
    }

    /**
     * Nâng cấp kênh điều khiển sang FTPS (Explicit TLS: AUTH TLS -> TLS Handshake -> PBSZ 0 -> PROT P)
     */
    public synchronized boolean upgradeToTLS() throws IOException {
        FTPResponse authResp = sendCommand(FTPCommand.AUTH, "TLS");
        if (authResp.getCode() != 234) {
            throw new IOException("Server không hỗ trợ AUTH TLS: " + authResp.getMessage());
        }
        try {
            SSLContext ctx = getOrCreateTrustingSSLContext();
            String host = controlSocket.getInetAddress().getHostAddress();
            int port = controlSocket.getPort();
            SSLSocket sslSocket = (SSLSocket) ctx.getSocketFactory().createSocket(controlSocket, host, port, true);
            sslSocket.setUseClientMode(true);
            sslSocket.setSoTimeout(15000);
            sslSocket.startHandshake();

            this.controlSocket = sslSocket;
            this.tlsEnabled = true;
            initStreams();
            log("[FTPS] Kênh điều khiển đã mã hóa TLS (" + sslSocket.getSession().getCipherSuite() + ").");

            FTPResponse pbszResp = sendCommand(FTPCommand.PBSZ, "0");
            FTPResponse protResp = sendCommand(FTPCommand.PROT, "P");
            this.dataProtectionEnabled = pbszResp.isSuccess() && protResp.isSuccess();
            if (dataProtectionEnabled) {
                log("[FTPS] Kênh dữ liệu đã bật bảo vệ mã hóa (PROT P).");
            }
            return true;
        } catch (Exception e) {
            throw new IOException("Lỗi bắt tay TLS (AUTH TLS): " + e.getMessage(), e);
        }
    }

    private SSLContext getOrCreateTrustingSSLContext() throws Exception {
        if (clientSslContext != null) return clientSslContext;
        TrustManager[] trustAll = new TrustManager[]{
                new X509TrustManager() {
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    @Override public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                    @Override public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, trustAll, new java.security.SecureRandom());
        clientSslContext = ctx;
        return clientSslContext;
    }

    public Socket wrapDataSocketIfProtected(Socket rawSocket, String host, int port) throws IOException {
        if (!tlsEnabled || !dataProtectionEnabled) {
            return rawSocket;
        }
        try {
            SSLContext ctx = getOrCreateTrustingSSLContext();
            SSLSocket sslData = (SSLSocket) ctx.getSocketFactory().createSocket(rawSocket, host, port, true);
            sslData.setUseClientMode(true);
            sslData.setSoTimeout(30000);
            sslData.startHandshake();
            return sslData;
        } catch (Exception e) {
            try { rawSocket.close(); } catch (IOException ignored) {}
            throw new IOException("Lỗi mã hóa TLS trên kênh dữ liệu: " + e.getMessage(), e);
        }
    }

    /**
     * Đàm phán chuẩn FTP: FEAT & OPTS UTF8 ON
     */
    public synchronized void negotiateCapabilities() {
        try {
            FTPResponse featResp = sendCommand(FTPCommand.FEAT, null);
            if (featResp.isSuccess() && featResp.getMessage() != null) {
                String msg = featResp.getMessage().toUpperCase();
                supportsMlsd = msg.contains("MLSD");
                if (msg.contains("UTF8")) {
                    sendCommand(FTPCommand.OPTS, "UTF8 ON");
                }
            }
        } catch (Exception ignored) {
            supportsMlsd = false;
        }
    }

    public boolean isTlsEnabled() { return tlsEnabled; }
    public boolean isDataProtectionEnabled() { return dataProtectionEnabled; }
    public boolean isSupportsMlsd() { return supportsMlsd; }

    public synchronized FTPResponse sendCommand(String command, String argument) throws IOException {
        if (!connected) {
            throw new IllegalStateException("Chưa kết nối đến FTP Server.");
        }

        String fullCommand = (argument != null && !argument.trim().isEmpty())
                ? command + " " + argument
                : command;

        if ("PASS".equalsIgnoreCase(command)) {
            log("Lệnh: PASS ********");
        } else {
            log("Lệnh: " + fullCommand);
        }

        writer.write(fullCommand + "\r\n");
        writer.flush();

        return readResponse();
    }

    public synchronized FTPResponse readResponse() throws IOException {
        String line = reader.readLine();
        if (line == null) {
            log("Lỗi: Kết nối bị ngắt từ Server.");
            closeQuietly();
            if (disconnectListener != null) {
                disconnectListener.accept("Máy chủ đã đóng kết nối (bị quản trị viên ngắt hoặc Server dừng).");
            }
            return new FTPResponse(421, "Kết nối bị ngắt từ Server");
        }

        FTPResponse firstLineResponse = FTPResponseParser.parse(line);

        if (line.length() >= 4 && line.charAt(3) == '-') {
            StringBuilder fullMessage = new StringBuilder(firstLineResponse.getMessage());
            log("Phản hồi: " + line);
            String endPrefix = firstLineResponse.getCode() + " ";
            while ((line = reader.readLine()) != null) {
                fullMessage.append("\n").append(line);
                log("Phản hồi: " + line);
                if (line.startsWith(endPrefix)) {
                    break;
                }
            }
            FTPResponse multiResp = new FTPResponse(firstLineResponse.getCode(), fullMessage.toString());
            if (multiResp.getCode() == 421) {
                closeQuietly();
                if (disconnectListener != null) {
                    disconnectListener.accept(multiResp.getMessage());
                }
            }
            return multiResp;
        }

        log("Phản hồi: " + line);
        if (firstLineResponse.getCode() == 421 && connected) {
            closeQuietly();
            if (disconnectListener != null) {
                disconnectListener.accept(firstLineResponse.getMessage());
            }
        }
        return firstLineResponse;
    }

    public synchronized void disconnect() {
        try {
            if (connected) {
                sendCommand(FTPCommand.QUIT, null);
            }
        } catch (IOException ignored) {
        } finally {
            closeQuietly();
            log("Trạng thái: Đã ngắt kết nối khỏi máy chủ.");
        }
    }

    private void closeQuietly() {
        try { if (reader != null) reader.close(); } catch (IOException ignored) {}
        try { if (writer != null) writer.close(); } catch (IOException ignored) {}
        try { if (controlSocket != null) controlSocket.close(); } catch (IOException ignored) {}
        connected = false;
        tlsEnabled = false;
        dataProtectionEnabled = false;
    }

    public boolean isConnected() {
        return connected && controlSocket != null && !controlSocket.isClosed();
    }

    public String getLocalHostAddress() {
        if (controlSocket != null && controlSocket.getLocalAddress() != null) {
            return controlSocket.getLocalAddress().getHostAddress();
        }
        return "127.0.0.1";
    }
}
