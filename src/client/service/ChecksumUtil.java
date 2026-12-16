package client.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Tiện ích tính toán mã băm (Checksum) MD5 / SHA-256 cho tập tin
 * phục vụ kiểm tra tính toàn vẹn dữ liệu sau khi truyền tải.
 */
public class ChecksumUtil {

    public static String computeSHA256(File file) throws IOException {
        return computeChecksum(file, "SHA-256");
    }

    public static String computeMD5(File file) throws IOException {
        return computeChecksum(file, "MD5");
    }

    public static String computeChecksum(File file, String algorithm) throws IOException {
        if (file == null || !file.exists() || !file.isFile()) {
            throw new IOException("Tập tin không tồn tại để tính checksum.");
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
            throw new IOException("Thuật toán băm không được hỗ trợ: " + algorithm, e);
        }
    }
}
