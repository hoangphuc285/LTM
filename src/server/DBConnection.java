package server;

import java.io.File;
import java.io.FileInputStream;
import java.sql.*;
import java.util.Properties;

/**
 * Quản lý kết nối MySQL (đọc cấu hình từ config/db.properties hoặc biến môi trường)
 * Tự động khởi tạo Database và Bảng nếu chưa có!
 */
public class DBConnection {
    private static String HOST = "localhost";
    private static int PORT = 3306;
    private static String DB_NAME = "ftp_server_db";
    private static String USER = "root";
    private static String PASSWORD = "";

    private static boolean initialized = false;
    private static String statusMessage = "Chưa kết nối";

    static {
        loadConfig();
    }

    private static void loadConfig() {
        File cfg = new File("config/db.properties");
        if (cfg.exists()) {
            Properties p = new Properties();
            try (FileInputStream fis = new FileInputStream(cfg)) {
                p.load(fis);
                HOST = p.getProperty("db.host", HOST).trim();
                PORT = Integer.parseInt(p.getProperty("db.port", String.valueOf(PORT)).trim());
                DB_NAME = p.getProperty("db.name", DB_NAME).trim();
                USER = p.getProperty("db.user", USER).trim();
                PASSWORD = p.getProperty("db.password", PASSWORD);
            } catch (Exception ignored) {}
        }
        if (System.getenv("FTP_DB_HOST") != null) HOST = System.getenv("FTP_DB_HOST");
        if (System.getenv("FTP_DB_USER") != null) USER = System.getenv("FTP_DB_USER");
        if (System.getenv("FTP_DB_PASSWORD") != null) PASSWORD = System.getenv("FTP_DB_PASSWORD");
    }

    public static String getStatusMessage() {
        return statusMessage;
    }

    /**
     * Tự động khởi tạo CSDL và các Bảng khi khởi động Server
     * @return true nếu kết nối và khởi tạo MySQL thành công
     */
    public static synchronized boolean initializeDatabase() {
        if (initialized) return true;

        try {
            // Nạp Driver MySQL
            Class.forName("com.mysql.cj.jdbc.Driver");

            // 1. Kết nối tạm vào MySQL Server để tạo Database nếu chưa có
            String serverUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true";
            try (Connection conn = DriverManager.getConnection(serverUrl, USER, PASSWORD);
                 Statement stmt = conn.createStatement()) {

                stmt.executeUpdate("CREATE DATABASE IF NOT EXISTS " + DB_NAME + " CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            }

            // 2. Kết nối vào Database vừa tạo để tạo bảng users và transfer_logs
            try (Connection conn = getConnection();
                 Statement stmt = conn.createStatement()) {

                // Tạo bảng users (có cột quota_bytes và permissions)
                String createUsersTable = "CREATE TABLE IF NOT EXISTS users ("
                        + "id INT AUTO_INCREMENT PRIMARY KEY, "
                        + "username VARCHAR(50) NOT NULL UNIQUE, "
                        + "password VARCHAR(255) NOT NULL, "
                        + "quota_bytes BIGINT DEFAULT 524288000, "
                        + "permissions VARCHAR(10) DEFAULT 'RWD', "
                        + "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + ");";
                stmt.executeUpdate(createUsersTable);

                // Đảm bảo bảng cũ (nếu đã tồn tại trước đó) cũng có cột quota_bytes và permissions
                try {
                    stmt.executeUpdate("ALTER TABLE users ADD COLUMN quota_bytes BIGINT DEFAULT 524288000");
                } catch (SQLException ignored) {}
                try {
                    stmt.executeUpdate("ALTER TABLE users ADD COLUMN permissions VARCHAR(10) DEFAULT 'RWD'");
                } catch (SQLException ignored) {}

                // Tạo bảng transfer_logs để ghi nhật ký truyền tải file
                String createLogsTable = "CREATE TABLE IF NOT EXISTS transfer_logs ("
                        + "id INT AUTO_INCREMENT PRIMARY KEY, "
                        + "username VARCHAR(50) NOT NULL, "
                        + "client_ip VARCHAR(50), "
                        + "action_type ENUM('UPLOAD', 'DOWNLOAD') NOT NULL, "
                        + "file_name VARCHAR(255) NOT NULL, "
                        + "file_size BIGINT DEFAULT 0, "
                        + "transfer_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP"
                        + ");";
                stmt.executeUpdate(createLogsTable);

                // Kiểm tra nếu bảng users chưa có dữ liệu thì chèn 2 tài khoản mẫu (mật khẩu đã băm PBKDF2)
                ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM users");
                if (rs.next() && rs.getInt(1) == 0) {
                    String h1 = UserManager.hashPassword("123456");
                    String h2 = UserManager.hashPassword("123456");
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO users (username, password, quota_bytes, permissions) VALUES (?, ?, ?, ?), (?, ?, ?, ?)")) {
                        ps.setString(1, "user01");
                        ps.setString(2, h1);
                        ps.setLong(3, -1L);
                        ps.setString(4, "RWD");
                        ps.setString(5, "user02");
                        ps.setString(6, h2);
                        ps.setLong(7, 524288000L);
                        ps.setString(8, "RWD");
                        ps.executeUpdate();
                    }
                }
            }

            initialized = true;
            statusMessage = "Đã kết nối CSDL MySQL (ftp_server_db)";
            return true;
        } catch (Exception e) {
            initialized = false;
            statusMessage = "Chưa bật MySQL trong XAMPP hoặc sai cổng (" + e.getMessage() + ")";
            return false;
        }
    }

    /**
     * Lấy kết nối tới Database ftp_server_db
     */
    public static Connection getConnection() throws SQLException {
        String dbUrl = "jdbc:mysql://" + HOST + ":" + PORT + "/" + DB_NAME
                + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true";
        return DriverManager.getConnection(dbUrl, USER, PASSWORD);
    }

    /**
     * Ghi lại lịch sử truyền tải file (Upload / Download) vào bảng transfer_logs
     */
    public static void logTransfer(String username, String clientIp, String actionType, String fileName, long fileSize) {
        String sql = "INSERT INTO transfer_logs (username, client_ip, action_type, file_name, file_size) VALUES (?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username != null ? username : "anonymous");
            ps.setString(2, clientIp != null ? clientIp : "");
            ps.setString(3, actionType);
            ps.setString(4, fileName);
            ps.setLong(5, fileSize);
            ps.executeUpdate();
        } catch (Exception e) {
            System.err.println("[MySQL Log Error] " + e.getMessage());
        }
    }
}

