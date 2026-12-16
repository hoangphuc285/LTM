package server;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;

public class Server {
    private final int port;
    private final ServerGUI gui;
    private final UserManager userManager;
    private final FileManager fileManager;
    private ServerSocket serverSocket;
    private boolean isRunning = false;

    private static final String CONFIG_PATH = "config/users.conf";
    private static final String STORAGE_PATH = "storage";

    public Server(int port, ServerGUI gui) {
        this(port, gui, null, null);
    }

    public Server(int port, ServerGUI gui, UserManager userManager, FileManager fileManager) {
        this.port = port;
        this.gui = gui;
        this.userManager = (userManager != null) ? userManager : new UserManager(CONFIG_PATH);
        this.fileManager = (fileManager != null) ? fileManager : new FileManager(STORAGE_PATH);
    }

    public void start() {

        // Hiển thị trạng thái kết nối MySQL trực tiếp lên màn hình Server GUI
        if (userManager.isDatabaseConnected()) {
            gui.log("[OK] [MySQL] Ket noi thanh cong! Dang su dung CSDL 'ftp_server_db'.");
        } else {
            gui.log("[CANH BAO] [MySQL] " + DBConnection.getStatusMessage());
            gui.log("[INFO] [Server] Chua bat MySQL trong XAMPP -> Dang dung danh sach user du phong.");
        }

        try {
            serverSocket = new ServerSocket(port);
            isRunning = true;
            gui.log("FTP Server đã khởi động thành công trên cổng " + port);

            while (isRunning && !serverSocket.isClosed()) {
                Socket clientSocket = serverSocket.accept();
                String clientIp = clientSocket.getInetAddress().getHostAddress() + ":" + clientSocket.getPort();

                gui.log("Client kết nối mới từ IP: " + clientIp);
                gui.addClient(clientIp);

                ClientSession session = new ClientSession(clientSocket, userManager, fileManager, gui, clientIp);
                new Thread(session).start();
            }
        } catch (IOException e) {
            if (isRunning) {
                gui.log("Lỗi Server: " + e.getMessage());
            }
        }
    }

    public void stop() {
        isRunning = false;
        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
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

