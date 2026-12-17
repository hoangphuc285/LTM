package server;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class Server {
    public static final int MAX_CLIENTS = 20;
    public static final int MAX_SESSIONS_PER_USER = 5;

    private final int port;
    private final ServerGUI gui;
    private final UserManager userManager;
    private final FileManager fileManager;
    private ServerSocket serverSocket;
    private ExecutorService clientPool;
    private final AtomicInteger activeClientCount = new AtomicInteger(0);
    private final Map<String, ClientSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> userSessionCounts = new ConcurrentHashMap<>();
    private boolean isRunning = false;

    private static final String CONFIG_PATH = "config/users.conf";
    public static final String DEFAULT_STORAGE_PATH = "src/server/storage";

    public Server(int port, ServerGUI gui) {
        this(port, gui, null, null);
    }

    public Server(int port, ServerGUI gui, UserManager userManager, FileManager fileManager) {
        this.port = port;
        this.gui = gui;
        this.userManager = (userManager != null) ? userManager : new UserManager(CONFIG_PATH);
        this.fileManager = (fileManager != null) ? fileManager : new FileManager(DEFAULT_STORAGE_PATH);
    }

    public void start() {
        if (userManager.isDatabaseConnected()) {
            gui.log("[OK] [MySQL] Ket noi thanh cong! Dang su dung CSDL 'ftp_server_db'.");
        } else {
            gui.log("[CANH BAO] [MySQL] " + DBConnection.getStatusMessage());
            gui.log("[INFO] [Server] Chua bat MySQL trong XAMPP -> Dang dung danh sach user du phong.");
        }

        // Khởi tạo chứng chỉ TLS cho FTPS (Explicit TLS)
        try {
            TLSContextFactory.getServerSSLContext();
            gui.log("[OK] [FTPS] San sang ho tro AUTH TLS / PBSZ / PROT P.");
        } catch (Exception e) {
            gui.log("[CANH BAO] [FTPS] Khong the khoi tao SSLContext: " + e.getMessage());
        }

        clientPool = Executors.newFixedThreadPool(MAX_CLIENTS);

        try {
            serverSocket = new ServerSocket(port);
            isRunning = true;
            gui.log("FTP/FTPS Server đã khởi động trên cổng " + port + " (Tối đa " + MAX_CLIENTS + " client đồng thời)");

            while (isRunning && !serverSocket.isClosed()) {
                Socket clientSocket = serverSocket.accept();
                String clientIp = clientSocket.getInetAddress().getHostAddress() + ":" + clientSocket.getPort();

                if (activeClientCount.get() >= MAX_CLIENTS) {
                    gui.log("[CẢNH BÁO] Từ chối kết nối " + clientIp + " do đạt giới hạn " + MAX_CLIENTS + " client.");
                    try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(clientSocket.getOutputStream(), StandardCharsets.UTF_8))) {
                        w.write("421 Too many connections (" + MAX_CLIENTS + "), try again later.\r\n");
                        w.flush();
                    } catch (IOException ignored) {}
                    try { clientSocket.close(); } catch (IOException ignored) {}
                    continue;
                }

                gui.log("Client kết nối mới từ IP: " + clientIp);
                gui.addClient(clientIp);
                activeClientCount.incrementAndGet();

                ClientSession session = new ClientSession(clientSocket, userManager, fileManager, gui, clientIp, this, () -> {
                    activeSessions.remove(clientIp);
                    activeClientCount.decrementAndGet();
                });
                activeSessions.put(clientIp, session);
                clientPool.submit(session);
            }
        } catch (IOException e) {
            if (isRunning) {
                gui.log("Lỗi Server: " + e.getMessage());
            }
        } finally {
            if (clientPool != null && !clientPool.isShutdown()) {
                clientPool.shutdownNow();
            }
        }
    }

    public synchronized boolean tryAcquireUserSession(String username) {
        if (username == null) return false;
        String key = username.trim().toLowerCase();
        AtomicInteger count = userSessionCounts.computeIfAbsent(key, k -> new AtomicInteger(0));
        if (count.get() >= MAX_SESSIONS_PER_USER) {
            return false;
        }
        count.incrementAndGet();
        return true;
    }

    public synchronized void releaseUserSession(String username) {
        if (username == null) return;
        String key = username.trim().toLowerCase();
        AtomicInteger count = userSessionCounts.get(key);
        if (count != null && count.decrementAndGet() <= 0) {
            userSessionCounts.remove(key);
        }
    }

    public int getUserSessionCount(String username) {
        if (username == null) return 0;
        AtomicInteger count = userSessionCounts.get(username.trim().toLowerCase());
        return count != null ? count.get() : 0;
    }

    public boolean kickClient(String clientIp) {
        if (clientIp == null) return false;
        ClientSession session = activeSessions.remove(clientIp);
        if (session != null) {
            session.forceDisconnect("421 Ngat ket noi cuong che boi quan tri vien.");
            return true;
        }
        return false;
    }

    public void stop() {
        isRunning = false;
        try {
            for (ClientSession s : activeSessions.values()) {
                s.forceDisconnect("421 Server dang dung hoat dong.");
            }
            activeSessions.clear();
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
            if (clientPool != null) {
                clientPool.shutdownNow();
            }
            gui.log("FTP Server đã dừng hoạt động.");
        } catch (IOException e) {
            gui.log("Lỗi khi đóng Server: " + e.getMessage());
        }
    }

    public boolean isRunning() {
        return isRunning;
    }
}
