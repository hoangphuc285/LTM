package server;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

public class UserManager {
    public static final long DEFAULT_QUOTA_BYTES = 500L * 1024 * 1024; // 500 MB
    public static final String DEFAULT_PERMISSIONS = "RWD";
    public static final int PBKDF2_ITERATIONS = 65536;
    public static final int PBKDF2_KEY_BITS = 256;

    public static final int MAX_FAILED_ATTEMPTS = 5;
    public static final long LOCK_DURATION_MS = 60_000L; // Khóa 60 giây khi sai quá 5 lần

    private final Properties fallbackUsers = new Properties();
    private final Map<String, Long> fallbackQuotas = new ConcurrentHashMap<>();
    private final Map<String, String> fallbackPermissions = new ConcurrentHashMap<>();
    private final Map<String, FailedLoginState> failedLoginMap = new ConcurrentHashMap<>();
    private boolean isDatabaseConnected = false;

    private static class FailedLoginState {
        int attempts;
        long lockedUntilMs;
    }

    public UserManager(String configPath) {
        isDatabaseConnected = DBConnection.initializeDatabase();
        loadFallbackUsers(configPath);

        fallbackQuotas.put("user01", -1L);
        fallbackQuotas.put("user02", 500L * 1024 * 1024);
        fallbackQuotas.put("anonymous", 200L * 1024 * 1024);

        fallbackPermissions.put("user01", "RWD");
        fallbackPermissions.put("user02", "RWD");
        fallbackPermissions.put("anonymous", "R");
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

        if (!loaded || fallbackUsers.isEmpty()) {
            fallbackUsers.setProperty("user01", hashPassword("123456"));
            fallbackUsers.setProperty("user02", hashPassword("123456"));
        }
    }

    public boolean isDatabaseConnected() {
        return isDatabaseConnected;
    }

    /**
     * Băm mật khẩu chuẩn PBKDF2WithHmacSHA256 kèm salt ngẫu nhiên 16 byte
     */
    public static String hashPassword(String plainPassword) {
        if (plainPassword == null) plainPassword = "";
        try {
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            PBEKeySpec spec = new PBEKeySpec(plainPassword.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] hash = skf.generateSecret(spec).getEncoded();
            return "$pbkdf2$" + PBKDF2_ITERATIONS + "$"
                    + Base64.getEncoder().encodeToString(salt) + "$"
                    + Base64.getEncoder().encodeToString(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Không thể băm mật khẩu PBKDF2", e);
        }
    }

    /**
     * Xác thực mật khẩu hỗ trợ PBKDF2, SHA-256 cũ và plaintext legacy
     */
    public static boolean verifyPassword(String plainPassword, String storedPassword) {
        if (plainPassword == null || storedPassword == null) return false;
        if (storedPassword.startsWith("$pbkdf2$")) {
            String[] parts = storedPassword.split("\\$");
            if (parts.length != 5) return false;
            try {
                int iterations = Integer.parseInt(parts[2]);
                byte[] salt = Base64.getDecoder().decode(parts[3]);
                byte[] expectedHash = Base64.getDecoder().decode(parts[4]);
                PBEKeySpec spec = new PBEKeySpec(plainPassword.toCharArray(), salt, iterations, expectedHash.length * 8);
                SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                byte[] actualHash = skf.generateSecret(spec).getEncoded();
                return MessageDigest.isEqual(expectedHash, actualHash);
            } catch (Exception e) {
                return false;
            }
        }
        if (storedPassword.startsWith("$sha256$")) {
            String[] parts = storedPassword.split("\\$");
            if (parts.length != 4) return false;
            try {
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] expectedHash = Base64.getDecoder().decode(parts[3]);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                md.update(salt);
                byte[] actualHash = md.digest(plainPassword.getBytes(StandardCharsets.UTF_8));
                return MessageDigest.isEqual(expectedHash, actualHash);
            } catch (Exception e) {
                return false;
            }
        }
        return plainPassword.equals(storedPassword);
    }

    // --- Giới hạn đăng nhập sai (Brute-Force Protection) ---

    public boolean isLoginLocked(String key) {
        if (key == null) return false;
        FailedLoginState st = failedLoginMap.get(key);
        if (st == null) return false;
        if (st.lockedUntilMs > System.currentTimeMillis()) {
            return true;
        }
        if (st.lockedUntilMs > 0) {
            failedLoginMap.remove(key);
        }
        return false;
    }

    public long getRemainingLockSeconds(String key) {
        if (key == null) return 0;
        FailedLoginState st = failedLoginMap.get(key);
        if (st == null) return 0;
        long rem = st.lockedUntilMs - System.currentTimeMillis();
        return rem > 0 ? (rem + 999) / 1000 : 0;
    }

    public int recordLoginFailure(String key) {
        if (key == null) return 0;
        FailedLoginState st = failedLoginMap.computeIfAbsent(key, k -> new FailedLoginState());
        synchronized (st) {
            if (st.lockedUntilMs > 0 && st.lockedUntilMs <= System.currentTimeMillis()) {
                st.attempts = 0;
                st.lockedUntilMs = 0;
            }
            st.attempts++;
            if (st.attempts >= MAX_FAILED_ATTEMPTS) {
                st.lockedUntilMs = System.currentTimeMillis() + LOCK_DURATION_MS;
            }
            return st.attempts;
        }
    }

    public void recordLoginSuccess(String key) {
        if (key != null) {
            failedLoginMap.remove(key);
        }
    }

    // --- Xác thực & Quản lý tài khoản ---

    public boolean userExists(String username) {
        if (username == null) return false;
        if ("anonymous".equalsIgnoreCase(username.trim())) {
            return true;
        }

        if (isDatabaseConnected) {
            String sql = "SELECT 1 FROM users WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return true;
                }
            } catch (SQLException ignored) {}
        }

        return fallbackUsers.containsKey(username);
    }

    public boolean authenticate(String username, String password) {
        if (username == null) return false;
        if ("anonymous".equalsIgnoreCase(username.trim())) {
            return true;
        }

        if (isDatabaseConnected) {
            String sql = "SELECT password FROM users WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String stored = rs.getString("password");
                        if (verifyPassword(password, stored)) {
                            if (!stored.startsWith("$pbkdf2$")) {
                                upgradePasswordHash(username, password);
                            }
                            return true;
                        }
                        return false;
                    }
                }
            } catch (SQLException ignored) {}
        }

        String storedFallback = fallbackUsers.getProperty(username);
        if (storedFallback != null && verifyPassword(password, storedFallback)) {
            if (!storedFallback.startsWith("$pbkdf2$")) {
                fallbackUsers.setProperty(username, hashPassword(password));
            }
            return true;
        }
        return false;
    }

    private void upgradePasswordHash(String username, String plainPassword) {
        String sql = "UPDATE users SET password = ? WHERE username = ?";
        try (Connection conn = DBConnection.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, hashPassword(plainPassword));
            ps.setString(2, username);
            ps.executeUpdate();
        } catch (SQLException ignored) {}
    }

    public boolean registerUser(String username, String password) {
        return registerUser(username, password, DEFAULT_QUOTA_BYTES, DEFAULT_PERMISSIONS);
    }

    public boolean registerUser(String username, String password, long quotaBytes) {
        return registerUser(username, password, quotaBytes, DEFAULT_PERMISSIONS);
    }

    public boolean registerUser(String username, String password, long quotaBytes, String permissions) {
        if (username == null || username.trim().isEmpty()) return false;
        String cleanUser = username.trim();
        String perms = normalizePermissions(permissions);
        String hashed = hashPassword(password != null ? password : "");

        fallbackUsers.setProperty(cleanUser, hashed);
        fallbackQuotas.put(cleanUser, quotaBytes);
        fallbackPermissions.put(cleanUser, perms);

        if (isDatabaseConnected) {
            String sql = "INSERT INTO users (username, password, quota_bytes, permissions) VALUES (?, ?, ?, ?) "
                    + "ON DUPLICATE KEY UPDATE password = VALUES(password), quota_bytes = VALUES(quota_bytes), permissions = VALUES(permissions)";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, cleanUser);
                ps.setString(2, hashed);
                ps.setLong(3, quotaBytes);
                ps.setString(4, perms);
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
        fallbackPermissions.remove(username);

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

    // --- Phân quyền đọc / ghi / xóa cho từng user ---

    public static String normalizePermissions(String perms) {
        if (perms == null || perms.trim().isEmpty()) return "R";
        String up = perms.toUpperCase();
        StringBuilder sb = new StringBuilder();
        if (up.contains("R")) sb.append("R");
        if (up.contains("W")) sb.append("W");
        if (up.contains("D")) sb.append("D");
        return sb.length() == 0 ? "R" : sb.toString();
    }

    public String getUserPermissions(String username) {
        if (username == null) return "R";
        if ("anonymous".equalsIgnoreCase(username.trim())) {
            return fallbackPermissions.getOrDefault("anonymous", "R");
        }
        if (isDatabaseConnected) {
            String sql = "SELECT permissions FROM users WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, username);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String p = normalizePermissions(rs.getString("permissions"));
                        fallbackPermissions.put(username, p);
                        return p;
                    }
                }
            } catch (SQLException ignored) {}
        }
        return fallbackPermissions.getOrDefault(username, DEFAULT_PERMISSIONS);
    }

    public void setUserPermissions(String username, String permissions) {
        if (username == null) return;
        String norm = normalizePermissions(permissions);
        fallbackPermissions.put(username, norm);

        if (isDatabaseConnected && !"anonymous".equalsIgnoreCase(username)) {
            String sql = "UPDATE users SET permissions = ? WHERE username = ?";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, norm);
                ps.setString(2, username);
                ps.executeUpdate();
            } catch (SQLException e) {
                System.err.println("[MySQL Error] Không thể cập nhật quyền: " + e.getMessage());
            }
        }
    }

    public boolean canRead(String username) {
        return getUserPermissions(username).contains("R");
    }

    public boolean canWrite(String username) {
        return !"anonymous".equalsIgnoreCase(username) && getUserPermissions(username).contains("W");
    }

    public boolean canDelete(String username) {
        return !"anonymous".equalsIgnoreCase(username) && getUserPermissions(username).contains("D");
    }

    // --- Hạn mức dung lượng (Quota) ---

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

    public Map<String, Long> getAllUsersWithQuota() {
        Map<String, Long> result = new LinkedHashMap<>();
        if (isDatabaseConnected) {
            String sql = "SELECT username, quota_bytes, permissions FROM users ORDER BY id ASC";
            try (Connection conn = DBConnection.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String u = rs.getString("username");
                    long q = rs.getLong("quota_bytes");
                    String p = normalizePermissions(rs.getString("permissions"));
                    result.put(u, q);
                    fallbackQuotas.put(u, q);
                    fallbackPermissions.put(u, p);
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
