package server;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

/**
 * Khởi tạo SSLContext cho FTPS (Explicit TLS: AUTH TLS, PBSZ, PROT P).
 * Tự động tạo keystore tự ký PKCS12 (config/server.p12) bằng keytool của JDK nếu chưa tồn tại.
 */
public class TLSContextFactory {
    private static final String KEYSTORE_PATH = "config/server.p12";
    private static final char[] KEYSTORE_PASS = "ftpserver2026".toCharArray();

    private static volatile SSLContext cachedContext;

    public static synchronized SSLContext getServerSSLContext() throws Exception {
        if (cachedContext != null) return cachedContext;

        File ksFile = new File(KEYSTORE_PATH);
        if (!ksFile.exists()) {
            generateSelfSignedKeystore(ksFile);
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(ksFile)) {
            ks.load(fis, KEYSTORE_PASS);
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, KEYSTORE_PASS);

        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        cachedContext = ctx;
        return cachedContext;
    }

    private static void generateSelfSignedKeystore(File ksFile) throws Exception {
        if (ksFile.getParentFile() != null && !ksFile.getParentFile().exists()) {
            ksFile.getParentFile().mkdirs();
        }

        String javaHome = System.getProperty("java.home");
        String exeName = System.getProperty("os.name", "").toLowerCase().contains("win") ? "keytool.exe" : "keytool";
        File keytool = new File(javaHome + File.separator + "bin" + File.separator + exeName);
        String keytoolCmd = keytool.exists() ? keytool.getAbsolutePath() : "keytool";

        List<String> cmd = new ArrayList<>();
        cmd.add(keytoolCmd);
        cmd.add("-genkeypair");
        cmd.add("-alias"); cmd.add("ftpserver");
        cmd.add("-keyalg"); cmd.add("RSA");
        cmd.add("-keysize"); cmd.add("2048");
        cmd.add("-storetype"); cmd.add("PKCS12");
        cmd.add("-keystore"); cmd.add(ksFile.getAbsolutePath());
        cmd.add("-storepass"); cmd.add(new String(KEYSTORE_PASS));
        cmd.add("-validity"); cmd.add("3650");
        cmd.add("-dname"); cmd.add("CN=JavaFTPServer, OU=DoAnCoSo4, O=University, L=HCM, C=VN");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        int exit = p.waitFor();
        if (exit != 0 || !ksFile.exists()) {
            throw new IllegalStateException("Không thể tạo chứng chỉ TLS tự ký bằng keytool (exit=" + exit + ")");
        }
    }
}
