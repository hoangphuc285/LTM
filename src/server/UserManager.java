package server;

import java.io.File;
import java.io.FileInputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

public class UserManager {
    public static final long DEFAULT_QUOTA_BYTES = 500L * 1024 * 1024; // 500 MB
    private final Properties fallbackUsers = new Properties();
    private final Map<String, Long> fallbackQuotas = new ConcurrentHashMap<>();
    private boolean isDatabaseConnected = false;

    public UserManager(String configPath) {
        // 1. Thử kết nối và khởi tạo MySQL Database
        isDatabaseConnected = DBConnection.initializeDatabase();

        // 2. Nạp file cấu hình dự phòng (tìm ở nhiều vị trí)
        loadFallbackUsers(configPath);

        // 3. Khởi tạo hạn mức mặc định trong bộ nhớ
        fallbackQuotas.put("user01", -1L); // Không giới hạn
        fallbackQuotas.put("user02", 500L * 1024 * 1024); // 500 MB
        fallbackQuotas.put("anonymous", 200L * 1024 * 1024); // 200 MB
    }

    private void loadFallbackUsers(String preferredPath) {
        String[] potentialPaths = {
                preferredPath,
                "config/users.conf",
                "src/server/config/users.conf",
                "../config/users.conf"
        };

        boolean loaded = false;
        for (String p : potentialPaths) {
            if (p == null) continue;
            File file = new File(p);
            if (file.exists()) {
                try (FileInputStream fis = new FileInputStream(file)) {
                    fallbackUsers.load(fis);
                    loaded = true;
                    break;
                } catch (Exception ignored) {}
            }
        }

        if (!loaded) {
            // Mặc định nạp 2 user cơ bản trong bộ nhớ nếu không tìm thấy file nào
            fallbackUsers.setProperty("user01", "123456");
            fallbackUsers.setProperty("user02", "123456");
        }
    }

    public boolean isDatabaseConnected() {
        return isDatabaseConnected;
    }

    /**
     * Kiểm tra username có tồn tại không (ưu tiên MySQL, fallback file cấu hình, hỗ trợ anonymous)
     */
    public boolean userExists(String username) {
        if (username == null) return false;
        if ("anonymous".equalsIgnoreCase(username.trim())) {
            return true;
        }

        String sql = "SELECT 1 FROM users WHERE username = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return true;
            }
        } catch (SQLException ignored) {}

        // Fallback kiểm tra cấu hình dự phòng
        return fallbackUsers.containsKey(username);
    }

    /**
     * Xác thực thông tin đăng nhập (ưu tiên MySQL, fallback file cấu hình, hỗ trợ anonymous)
     */
    public boolean authenticate(String username, String password) {
        if (username == null) return false;
        if ("anonymous".equalsIgnoreCase(username.trim())) {
            return true; // Người dùng ẩn danh được phép truy cập
        }

        String sql = "SELECT 1 FROM users WHERE username = ? AND password = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, username);
            ps.setString(2, password);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return true;
            }
        } catch (SQLException ignored) {}

        // Fallback kiểm tra cấu hình dự phòng
        return fallbackUsers.containsKey(username) && fallbackUsers.getProperty(username).equals(password);
    }

    /**
     * Thêm tài khoản mới trực tiếp vào MySQL và bộ nhớ dự phòng
     */
    public boolean registerUser(String username, String password) {
        return registerUser(username, password, DEFAULT_QUOTA_BYTES);
    }

    public boolean registerUser(String username, String password, long quotaBytes) {
        if (username == null || username.trim().isEmpty()) return false;
        String cleanUser = username.trim();
        fallbackUsers.setProperty(cleanUser, password != null ? password : "");
        fallbackQuotas.put(cleanUser, quotaBytes);

        if (isDatabaseConnected) {
            String sql = "INSERT INTO users (username, password, quota_bytes) VALUES (?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE password = VALUES(password), quota_bytes = VALUES(quota_bytes)";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, cleanUser);
                ps.setString(2, password != null ? password : "");
                ps.setLong(3, quotaBytes);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                System.err.println("[MySQL Error] Không thể thêm tài khoản: " + e.getMessage());
            }
        }
        return true;
    }

    public boolean deleteUser(String username) {
        if (username == null) return false;
        fallbackUsers.remove(username);
        fallbackQuotas.remove(username);

        if (isDatabaseConnected) {
            String sql = "DELETE FROM users WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, username);
                ps.executeUpdate();
            } catch (SQLException e) {
                System.err.println("[MySQL Error] Không thể xóa tài khoản: " + e.getMessage());
            }
        }
        return true;
    }

    /**
     * Lấy hạn mức dung lượng (bytes) của user (-1 nếu không giới hạn)
     */
    public long getUserQuotaBytes(String username) {
        if (username == null) return DEFAULT_QUOTA_BYTES;
        if ("anonymous".equalsIgnoreCase(username.trim())) {
            return fallbackQuotas.getOrDefault("anonymous", 200L * 1024 * 1024);
        }

        if (isDatabaseConnected) {
            String sql = "SELECT quota_bytes FROM users WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long q = rs.getLong("quota_bytes");
                        fallbackQuotas.put(username, q);
                        return q;
                    }
                }
            } catch (SQLException ignored) {}
        }

        return fallbackQuotas.getOrDefault(username, DEFAULT_QUOTA_BYTES);
    }

    /**
     * Cập nhật hạn mức dung lượng (bytes) cho user (-1 = không giới hạn)
     */
    public void setUserQuotaBytes(String username, long quotaBytes) {
        if (username == null) return;
        fallbackQuotas.put(username, quotaBytes);

        if (isDatabaseConnected && !"anonymous".equalsIgnoreCase(username)) {
            String sql = "UPDATE users SET quota_bytes = ? WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, quotaBytes);
                ps.setString(2, username);
                ps.executeUpdate();
            } catch (SQLException e) {
                System.err.println("[MySQL Error] Không thể cập nhật quota: " + e.getMessage());
            }
        }
    }

    /**
     * Lấy toàn bộ danh sách user và hạn mức để hiển thị trên ServerGUI
     */
    public Map<String, Long> getAllUsersWithQuota() {
        Map<String, Long> result = new LinkedHashMap<>();
        if (isDatabaseConnected) {
            String sql = "SELECT username, quota_bytes FROM users ORDER BY id ASC";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String u = rs.getString("username");
                    long q = rs.getLong("quota_bytes");
                    result.put(u, q);
                    fallbackQuotas.put(u, q);
                }
            } catch (SQLException ignored) {}
        }
        for (String u : fallbackUsers.stringPropertyNames()) {
            result.putIfAbsent(u, fallbackQuotas.getOrDefault(u, DEFAULT_QUOTA_BYTES));
        }
        result.putIfAbsent("anonymous", fallbackQuotas.getOrDefault("anonymous", 200L * 1024 * 1024));
        return result;
    }
}

