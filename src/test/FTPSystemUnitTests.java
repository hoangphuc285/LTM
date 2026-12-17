package test;

import client.model.FTPFile;
import client.model.SiteProfile;
import client.model.TransferTask;
import client.network.FTPErrorExplainer;
import client.network.FTPResponse;
import client.network.FTPResponseParser;
import client.service.ChecksumUtil;
import client.service.FileTransferService;
import client.service.SiteManagerService;
import server.ClientSession;
import server.FTPCommandParser;
import server.FileManager;
import server.Server;
import server.TLSContextFactory;
import server.UserManager;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Bộ Unit Test tự động kiểm tra các module lõi của hệ thống FTP/FTPS:
 * - Chống Path Traversal & chuẩn hóa đường dẫn
 * - Parser lệnh/phản hồi FTP, LIST chuẩn UNIX và MLSD RFC 3659
 * - Bảo mật tài khoản (PBKDF2, khóa brute-force, phân quyền R/W/D, Quota)
 * - Checksum SHA-256/MD5 & mã hóa AES-GCM Site Manager
 */
public class FTPSystemUnitTests {

    private static int passed = 0;

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null && actual == null) return;
        if (expected != null && expected.equals(actual)) return;
        throw new AssertionError("ASSERTION FAILED (" + msg + "): expected=[" + expected + "], actual=[" + actual + "]");
    }

    public static void main(String[] args) throws Exception {
        testPathTraversalPrevention();
        testCommandAndResponseParsers();
        testPBKDF2PasswordHashing();
        testBruteForceLockout();
        testPermissionsAndQuota();
        testListAndMlsdParsers();
        testChecksumAndNestedPaths();
        testSiteManagerAesAndTlsFlag();
        testServerTLSContextInit();
        testErrorExplainerMessages();
        testMaxSessionsPerAccount();

        System.out.println("==========================================");
        System.out.println("ALL " + passed + " UNIT TEST SUITES PASSED!");
        System.out.println("==========================================");
    }

    private static void testPathTraversalPrevention() {
        File userHome = new File(System.getProperty("java.io.tmpdir"), "ftp_test_home");
        userHome.mkdirs();

        // Các đường dẫn tấn công Path Traversal phải bị trả về null
        assertTrue(ClientSession.resolveSafeUserPath(userHome, "/", "../../secret.txt") == null, "Block ../../secret.txt");
        assertTrue(ClientSession.resolveSafeUserPath(userHome, "/sub", "../../etc/passwd") == null, "Block /sub + ../../etc/passwd");
        assertTrue(ClientSession.resolveSafeUserPath(userHome, "/", "..\\..\\windows\\win.ini") == null, "Block backslash traversal");
        assertTrue(ClientSession.resolveSafeUserPath(userHome, "/", "..") == null, "Block .. from root");

        // Các đường dẫn hợp lệ phải nằm trong userHome
        File valid1 = ClientSession.resolveSafeUserPath(userHome, "/", "docs/báo cáo;1.txt");
        assertTrue(valid1 != null && valid1.toPath().normalize().startsWith(userHome.toPath().toAbsolutePath().normalize()),
                "Allow valid relative path");
        File valid2 = ClientSession.resolveSafeUserPath(userHome, "/docs", "../images/pic.png");
        assertTrue(valid2 != null && valid2.getName().equals("pic.png"), "Allow safe .. staying inside root");
        passed++;
        System.out.println("[PASS] testPathTraversalPrevention");
    }

    private static void testCommandAndResponseParsers() {
        FTPCommandParser p1 = new FTPCommandParser("stor báo cáo;1.txt");
        assertEquals("STOR", p1.getCommand(), "Command uppercase");
        assertEquals("báo cáo;1.txt", p1.getArgument(), "Preserve special chars in argument");

        FTPCommandParser p2 = new FTPCommandParser("   ");
        assertEquals("", p2.getCommand(), "Empty command");

        FTPResponse r1 = FTPResponseParser.parse("227 Entering Passive Mode (127,0,0,1,19,136)");
        assertEquals(227, r1.getCode(), "Parse 227 code");
        assertTrue(r1.isSuccess(), "2xx is success");

        FTPResponse r2 = FTPResponseParser.parse("552 Exceeded storage allocation.");
        assertEquals(552, r2.getCode(), "Parse 552 code");
        assertTrue(!r2.isSuccess(), "5xx is failure");
        passed++;
        System.out.println("[PASS] testCommandAndResponseParsers");
    }

    private static void testPBKDF2PasswordHashing() {
        String h1 = UserManager.hashPassword("MySecurePass!2026");
        String h2 = UserManager.hashPassword("MySecurePass!2026");
        assertTrue(h1.startsWith("$pbkdf2$65536$"), "PBKDF2 format prefix");
        assertTrue(!h1.equals(h2), "Unique random salt per hash");
        assertTrue(UserManager.verifyPassword("MySecurePass!2026", h1), "Verify correct PBKDF2 password");
        assertTrue(!UserManager.verifyPassword("WrongPass", h1), "Reject wrong PBKDF2 password");
        passed++;
        System.out.println("[PASS] testPBKDF2PasswordHashing");
    }

    private static void testBruteForceLockout() {
        UserManager um = new UserManager(null);
        String ip = "192.168.1.99";
        assertTrue(!um.isLoginLocked(ip), "Not locked initially");
        for (int i = 1; i < UserManager.MAX_FAILED_ATTEMPTS; i++) {
            um.recordLoginFailure(ip);
            assertTrue(!um.isLoginLocked(ip), "Not locked before max attempts: " + i);
        }
        um.recordLoginFailure(ip);
        assertTrue(um.isLoginLocked(ip), "Locked at max attempts");
        assertTrue(um.getRemainingLockSeconds(ip) > 0, "Remaining lock seconds > 0");
        um.recordLoginSuccess(ip);
        assertTrue(!um.isLoginLocked(ip), "Unlocked after success");
        passed++;
        System.out.println("[PASS] testBruteForceLockout");
    }

    private static void testPermissionsAndQuota() {
        UserManager um = new UserManager(null);
        um.registerUser("ro_user", "123", 1024L, "R");
        assertTrue(um.canRead("ro_user"), "Read allowed");
        assertTrue(!um.canWrite("ro_user"), "Write denied for R");
        assertTrue(!um.canDelete("ro_user"), "Delete denied for R");
        assertEquals(1024L, um.getUserQuotaBytes("ro_user"), "Quota stored");

        um.setUserPermissions("ro_user", "RW");
        assertTrue(um.canWrite("ro_user"), "Write allowed after RW");
        assertTrue(!um.canDelete("ro_user"), "Delete denied for RW");

        assertTrue(um.canRead("anonymous"), "Anonymous can read");
        assertTrue(!um.canWrite("anonymous"), "Anonymous cannot write");
        assertTrue(!um.canDelete("anonymous"), "Anonymous cannot delete");
        passed++;
        System.out.println("[PASS] testPermissionsAndQuota");
    }

    private static void testListAndMlsdParsers() throws Exception {
        FileTransferService fts = new FileTransferService(null);
        Method parseUnix = FileTransferService.class.getDeclaredMethod("parseListLine", String.class);
        parseUnix.setAccessible(true);

        FTPFile u1 = (FTPFile) parseUnix.invoke(fts, "-rw-r--r-- 1 owner group         4096 Dec 16 22:00 báo cáo;1.txt");
        assertTrue(u1 != null, "Unix file parsed");
        assertEquals("báo cáo;1.txt", u1.getName(), "Unix filename with semicolon");
        assertEquals(4096L, u1.getSize(), "Unix file size");
        assertTrue(!u1.isDirectory(), "Unix file is not dir");

        Method parseMlsd = FileTransferService.class.getDeclaredMethod("parseMlsdLine", String.class);
        parseMlsd.setAccessible(true);

        FTPFile m1 = (FTPFile) parseMlsd.invoke(fts, "type=file;size=2048;modify=20261216150000;perm=rwadf; tài liệu;mới.pdf");
        assertTrue(m1 != null, "MLSD file parsed");
        assertEquals("tài liệu;mới.pdf", m1.getName(), "MLSD filename with UTF-8 and semicolon");
        assertEquals(2048L, m1.getSize(), "MLSD size");

        FTPFile m2 = (FTPFile) parseMlsd.invoke(fts, "type=dir;modify=20261216150000;perm=elcmp; Thư mục con");
        assertTrue(m2 != null && m2.isDirectory() && "Thư mục con".equals(m2.getName()), "MLSD directory parsed");
        passed++;
        System.out.println("[PASS] testListAndMlsdParsers");
    }

    private static void testChecksumAndNestedPaths() throws Exception {
        File tmpDir = new File(System.getProperty("java.io.tmpdir"), "ftp_unit_" + System.currentTimeMillis());
        tmpDir.mkdirs();
        File f = new File(tmpDir, "data.bin");
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write("FTPS Integrity Checksum Test".getBytes(StandardCharsets.UTF_8));
        }
        FileManager fm = new FileManager(tmpDir.getAbsolutePath());
        assertEquals(ChecksumUtil.computeSHA256(f), fm.computeFileChecksum(f, "SHA-256"), "SHA-256 client/server match");
        assertEquals(ChecksumUtil.computeMD5(f), fm.computeFileChecksum(f, "MD5"), "MD5 client/server match");

        TransferTask task = new TransferTask("UP-1", TransferTask.Type.UPLOAD, f, "/level1/level2/data.bin");
        assertEquals("/level1/level2", task.getRemoteParentDir(), "Nested parent dir");
        assertEquals("data.bin", task.getRemoteFileName(), "Nested file name");
        passed++;
        System.out.println("[PASS] testChecksumAndNestedPaths");
    }

    private static void testSiteManagerAesAndTlsFlag() {
        List<SiteProfile> orig = SiteManagerService.loadSites();
        SiteProfile tlsProfile = new SiteProfile("unit_tls", "FTPS Test", "127.0.0.1", 2121, "user01", "Pass@123", false, true);
        orig.add(tlsProfile);
        SiteManagerService.saveSites(orig);

        List<SiteProfile> loaded = SiteManagerService.loadSites();
        SiteProfile found = loaded.stream().filter(s -> "unit_tls".equals(s.getId())).findFirst().orElse(null);
        assertTrue(found != null, "Saved TLS profile found");
        assertEquals("Pass@123", found.getPassword(), "AES-GCM decrypted password");
        assertTrue(found.isUseTls(), "TLS flag persisted");

        // Cleanup test profile
        loaded.removeIf(s -> "unit_tls".equals(s.getId()));
        SiteManagerService.saveSites(loaded);
        passed++;
        System.out.println("[PASS] testSiteManagerAesAndTlsFlag");
    }

    private static void testServerTLSContextInit() throws Exception {
        javax.net.ssl.SSLContext ctx = TLSContextFactory.getServerSSLContext();
        assertTrue(ctx != null && "TLS".equals(ctx.getProtocol()), "TLS SSLContext initialized");
        assertTrue(new File("config/server.p12").exists(), "Keystore config/server.p12 created");
        passed++;
        System.out.println("[PASS] testServerTLSContextInit");
    }

    private static void testErrorExplainerMessages() {
        String eUser = FTPErrorExplainer.explainLoginError(new FTPResponse(530, "Tai khoan khong ton tai (User not found)."), "abc");
        assertTrue(eUser.contains("Sai tài khoản"), "Explain missing user");
        String ePass = FTPErrorExplainer.explainLoginError(new FTPResponse(530, "Sai mat khau (Invalid password). Con 4 lan thu."), "user01");
        assertTrue(ePass.contains("Sai mật khẩu"), "Explain wrong password");
        String eQuota = FTPErrorExplainer.explain(new FTPResponse(552, "Vuot han muc dung luong (Quota)."));
        assertTrue(eQuota.contains("Storage Quota"), "Explain quota error");
        String eConn = FTPErrorExplainer.explainException("127.0.0.1", 2121, new java.net.ConnectException("Connection refused"));
        assertTrue(eConn.contains("FTP Server chưa được khởi động"), "Explain connection refused");
        String eDup = FTPErrorExplainer.explainLoginError(new FTPResponse(530, "Tai khoan 'user01' dang duoc su dung o noi khac. Khong the dang nhap dong thoi!"), "user01");
        assertTrue(eDup.contains("không cho phép truy cập đồng thời"), "Explain concurrent login block");
        passed++;
        System.out.println("[PASS] testErrorExplainerMessages");
    }

    private static void testMaxSessionsPerAccount() {
        Server s = new Server(2121, null);
        for (int i = 1; i <= Server.MAX_SESSIONS_PER_USER; i++) {
            assertTrue(s.tryAcquireUserSession("user01"), "Session " + i + " for user01 succeeds");
        }
        assertTrue(!s.tryAcquireUserSession("user01"), "6th session for user01 blocked (max 5)");
        assertEquals(Server.MAX_SESSIONS_PER_USER, s.getUserSessionCount("user01"), "Session count == 5");
        assertTrue(s.tryAcquireUserSession("user02"), "Different account user02 succeeds");

        s.releaseUserSession("user01");
        assertEquals(Server.MAX_SESSIONS_PER_USER - 1, s.getUserSessionCount("user01"), "Session count decremented to 4");
        assertTrue(s.tryAcquireUserSession("user01"), "New session allowed after release");
        passed++;
        System.out.println("[PASS] testMaxSessionsPerAccount");
    }
}
