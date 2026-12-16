package server;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public class FileManager {
    private final String baseStoragePath;

    public FileManager(String baseStoragePath) {
        if (baseStoragePath != null && !baseStoragePath.trim().isEmpty()) {
            File target = new File(baseStoragePath.trim());
            if (!target.exists()) {
                target.mkdirs();
            }
            this.baseStoragePath = target.getAbsolutePath();
        } else {
            File serverStorage = new File("src/server/storage");
            if (!serverStorage.exists()) {
                serverStorage.mkdirs();
            }
            this.baseStoragePath = serverStorage.getAbsolutePath();
        }
    }

    // Tạo đường dẫn dạng: storage/[username]
    public File getUserHomeDir(String username) {
        File dir = new File(baseStoragePath, username);
        if (!dir.exists()) {
            dir.mkdirs(); // Tự động khởi tạo cây thư mục nếu chưa tồn tại
        }
        return dir;
    }

    /**
     * Tính tổng dung lượng (bytes) đã sử dụng trong một thư mục (đệ quy)
     */
    public long getDirectorySize(File dir) {
        if (dir == null || !dir.exists()) return 0L;
        if (dir.isFile()) return dir.length();
        long total = 0L;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                total += getDirectorySize(child);
            }
        }
        return total;
    }

    /**
     * Tính tổng dung lượng (bytes) đã sử dụng của một user
     */
    public long getUserUsedSpace(String username) {
        if (username == null || username.isEmpty()) return 0L;
        return getDirectorySize(getUserHomeDir(username));
    }

    /**
     * Tính mã băm (MD5 / SHA-256) của tập tin trên Server
     */
    public String computeFileChecksum(File file, String algorithm) throws IOException {
        if (file == null || !file.exists() || !file.isFile()) {
            throw new IOException("File not found.");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            byte[] buffer = new byte[8192];
            int bytesRead;
            try (FileInputStream fis = new FileInputStream(file)) {
                while ((bytesRead = fis.read(buffer)) != -1) {
                    digest.update(buffer, 0, bytesRead);
                }
            }
            byte[] hashBytes = digest.digest();
            StringBuilder hex = new StringBuilder(hashBytes.length * 2);
            for (byte b : hashBytes) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("Unsupported algorithm: " + algorithm, e);
        }
    }
}

