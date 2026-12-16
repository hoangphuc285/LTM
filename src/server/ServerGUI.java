package server;

import client.view.UITheme;

import javax.swing.*;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.*;
import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;

public class ServerGUI extends JFrame {
    // 1. Thanh điều khiển phía trên
    private final JToggleButton btnStartStop = new JToggleButton("Khoi chay Server");
    private final JLabel lblStatus = new JLabel("Trạng thái: ĐÃ DỪNG", SwingConstants.LEFT);
    private final JTextField txtPort = new JTextField("2121", 5);
    private final JTextField txtStorage = new JTextField("src/server/storage", 14);
    private final JButton btnConfig = new JButton("Luu Cau hinh");
    private final JToggleButton btnThemeToggle = new JToggleButton("Giao dien Toi");

    // Tab 1: Clients Table
    private final DefaultTableModel clientTableModel = new DefaultTableModel(
            new String[]{"IP:Port", "Tài khoản", "Trạng thái", "Thư mục hiện tại", "Lệnh gần nhất", "Dữ liệu (Gửi/Nhận)", "Thời điểm kết nối"}, 0
    ) { @Override public boolean isCellEditable(int r, int c) { return false; } };
    private final JTable clientTable = new JTable(clientTableModel);
    private final JButton btnKickClient = new JButton("Ngat ket noi client (Kick)");

    // Tab 2: Users Management Table
    private final DefaultTableModel userTableModel = new DefaultTableModel(
            new String[]{"Tài khoản", "Quyền hạn", "Thư mục riêng", "Hạn mức (Quota)"}, 0
    ) { @Override public boolean isCellEditable(int r, int c) { return false; } };
    private final JTable userTable = new JTable(userTableModel);
    private final JButton btnAddUser    = new JButton("Them User");
    private final JButton btnSetQuota   = new JButton("Dat Han muc (Quota)");
    private final JButton btnSetPerms   = new JButton("Phan quyen (R/W/D)");
    private final JButton btnDeleteUser = new JButton("Xoa User");

    // Tab 3: File Storage Table
    private final DefaultTableModel fileTableModel = new DefaultTableModel(
            new String[]{"Tên Tập tin / Thư mục", "Kích thước", "Loại", "Ngày sửa đổi"}, 0
    ) { @Override public boolean isCellEditable(int r, int c) { return false; } };
    private final JTable fileTable = new JTable(fileTableModel);
    private final JLabel lblUserStorageHeader = new JLabel("Thư mục lưu trữ: (Chọn client hoặc user để xem)");

    // Tab 4: System Logs
    private final JTextPane logTextPane = new JTextPane();
    private final StyledDocument logDoc = logTextPane.getStyledDocument();
    private final JTextField txtLogFilter = new JTextField(15);
    private final JButton btnClearLog = new JButton("Xóa log");
    private final JButton btnExportLog = new JButton("Lưu log ra file...");

    // Status bar dưới cùng
    private final JLabel lblStatClients = new JLabel("Clients online: 0");
    private final JLabel lblStatTransfers = new JLabel("Tệp đã truyền: 0");
    private final JLabel lblStatBandwidth = new JLabel("Tổng dung lượng: 0 MB");
    private final JLabel lblStatUptime = new JLabel("Thời gian chạy: 00:00:00");

    private Server serverInstance;
    private FileManager fileManager = new FileManager("src/server/storage");
    private final UserManager userManager = new UserManager("config/users.conf");
    private final java.util.Map<String, long[]> clientTrafficMap = new java.util.concurrent.ConcurrentHashMap<>();
    private long totalServerBytes = 0;
    private long serverStartTime = 0;
    private javax.swing.Timer uptimeTimer;
    private int transferCount = 0;

    public ServerGUI() {
        setTitle("MyFTPServer - Dashboard Quản lý");
        setSize(1060, 700);
        setMinimumSize(new Dimension(880, 560));
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLocationRelativeTo(null);
        setLayout(new BorderLayout(5, 5));

        // 1. Toolbar trên cùng
        JPanel topToolbar = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 8));
        btnStartStop.setFont(UITheme.APP_FONT_BOLD);
        lblStatus.setForeground(client.view.AppColors.error());
        topToolbar.add(btnStartStop);
        topToolbar.add(lblStatus);
        topToolbar.add(new JSeparator(SwingConstants.VERTICAL));
        topToolbar.add(new JLabel("Cổng:"));
        topToolbar.add(txtPort);
        topToolbar.add(new JLabel("Thư mục gốc:"));
        topToolbar.add(txtStorage);
        topToolbar.add(btnConfig);
        topToolbar.add(new JSeparator(SwingConstants.VERTICAL));
        topToolbar.add(btnThemeToggle);
        add(topToolbar, BorderLayout.NORTH);

        // 2. Hệ thống các Tab quản lý
        JTabbedPane tabbedPane = new JTabbedPane();
        tabbedPane.addTab("Clients Dang Ket Noi",  createClientsPanel());
        tabbedPane.addTab("Quan Ly Nguoi Dung",     createUsersPanel());
        tabbedPane.addTab("Quan Ly Tap Tin",         createFilesPanel());
        tabbedPane.addTab("Nhat Ky He Thong",        createLogsPanel());
        add(tabbedPane, BorderLayout.CENTER);

        // 3. Thanh thống kê dưới đáy
        JPanel statusBar = new JPanel(new GridLayout(1, 4, 10, 0));
        statusBar.setBorder(BorderFactory.createEmptyBorder(6, 15, 6, 15));
        statusBar.add(lblStatClients);
        statusBar.add(lblStatTransfers);
        statusBar.add(lblStatBandwidth);
        statusBar.add(lblStatUptime);
        add(statusBar, BorderLayout.SOUTH);

        initCenterTableRenderers();
        initEvents();
        initDefaultUsers();
    }

    private void initCenterTableRenderers() {
        DefaultTableCellRenderer center = new DefaultTableCellRenderer();
        center.setHorizontalAlignment(SwingConstants.CENTER);
        for (int i = 0; i < clientTable.getColumnCount(); i++) {
            if (i == 2) {
                clientTable.getColumnModel().getColumn(i).setCellRenderer(new ClientStatusRenderer());
            } else if (i != 0) {
                clientTable.getColumnModel().getColumn(i).setCellRenderer(center);
            }
        }
    }

    private static class ClientStatusRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                                                       boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            JLabel lbl = (JLabel) super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            lbl.setHorizontalAlignment(SwingConstants.CENTER);
            String s = value != null ? value.toString() : "";
            boolean isOnline = s.contains("Online") || s.contains("Connected") || s.contains("Logged In");
            lbl.setIcon(new StatusDotIcon(isOnline ? new Color(34, 197, 94) : new Color(156, 163, 175)));
            if (!isSelected) {
                lbl.setForeground(isOnline ? new Color(22, 163, 74) : new Color(107, 114, 128));
            }
            return lbl;
        }
    }

    private static class StatusDotIcon implements Icon {
        private final Color color;
        StatusDotIcon(Color color) { this.color = color; }
        @Override public int getIconWidth() { return 10; }
        @Override public int getIconHeight() { return 10; }
        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.fillOval(x, y, 10, 10);
            g2.dispose();
        }
    }

    private JPanel createClientsPanel() {
        JPanel p = new JPanel(new BorderLayout(5, 5));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        p.add(new JScrollPane(clientTable), BorderLayout.CENTER);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        actions.add(btnKickClient);
        p.add(actions, BorderLayout.SOUTH);
        return p;
    }

    private JPanel createUsersPanel() {
        JPanel p = new JPanel(new BorderLayout(5, 5));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        p.add(new JScrollPane(userTable), BorderLayout.CENTER);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        actions.add(btnAddUser);
        actions.add(btnSetQuota);
        actions.add(btnSetPerms);
        actions.add(btnDeleteUser);
        p.add(actions, BorderLayout.SOUTH);
        return p;
    }

    private JPanel createFilesPanel() {
        JPanel p = new JPanel(new BorderLayout(5, 5));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        p.add(lblUserStorageHeader, BorderLayout.NORTH);
        p.add(new JScrollPane(fileTable), BorderLayout.CENTER);
        return p;
    }

    private JPanel createLogsPanel() {
        JPanel p = new JPanel(new BorderLayout(5, 5));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        logTextPane.setEditable(false);
        logTextPane.setFont(UITheme.MONO_FONT);

        JPanel toolBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        toolBar.add(new JLabel("Lọc theo Client/Keyword:"));
        toolBar.add(txtLogFilter);
        toolBar.add(btnClearLog);
        toolBar.add(btnExportLog);

        p.add(toolBar, BorderLayout.NORTH);
        p.add(new JScrollPane(logTextPane), BorderLayout.CENTER);
        return p;
    }

    private void initEvents() {
        btnThemeToggle.setSelected(client.view.AppColors.isDark());
        btnThemeToggle.setText(client.view.AppColors.isDark() ? "Giao dien Sang" : "Giao dien Toi");
        btnThemeToggle.addActionListener(e -> {
            boolean dark = btnThemeToggle.isSelected();
            btnThemeToggle.setText(dark ? "Giao dien Sang" : "Giao dien Toi");
            client.view.ThemeManager.toggle(dark);
        });

        btnStartStop.addActionListener(e -> toggleServer());

        btnConfig.addActionListener(e -> {
            JOptionPane.showMessageDialog(this, "Đã cập nhật cấu hình Server thành công!", "Cấu hình", JOptionPane.INFORMATION_MESSAGE);
        });

        clientTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int r = clientTable.getSelectedRow();
                if (r != -1) {
                    String user = (String) clientTableModel.getValueAt(r, 1);
                    refreshUserFiles(user);
                }
            }
        });

        btnKickClient.addActionListener(e -> {
            int r = clientTable.getSelectedRow();
            if (r == -1) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn client cần ngắt kết nối!", "Thông báo", JOptionPane.WARNING_MESSAGE);
                return;
            }
            String ip = (String) clientTableModel.getValueAt(r, 0);
            int confirm = JOptionPane.showConfirmDialog(this, "Bạn chắc chắn muốn ngắt kết nối client: " + ip + "?", "Xác nhận Kick", JOptionPane.YES_NO_OPTION);
            if (confirm == JOptionPane.YES_OPTION) {
                if (serverInstance != null) {
                    serverInstance.kickClient(ip);
                }
                markClientStatus(ip, "Offline (Kicked)");
                log("Quản trị viên đã ngắt kết nối cưỡng chế client: " + ip);
            }
        });

        btnAddUser.addActionListener(e -> {
            String u = JOptionPane.showInputDialog(this, "Nhập tên tài khoản mới:");
            if (u != null && !u.trim().isEmpty()) {
                String pwd = JOptionPane.showInputDialog(this, "Nhập mật khẩu cho " + u.trim() + ":");
                if (pwd != null) {
                    String quotaStr = JOptionPane.showInputDialog(this,
                            "Nhập hạn mức dung lượng (MB) cho " + u.trim() + " (-1 để Không giới hạn):", "500");
                    long quotaBytes = UserManager.DEFAULT_QUOTA_BYTES;
                    if (quotaStr != null) {
                        try {
                            long mb = Long.parseLong(quotaStr.trim());
                            quotaBytes = (mb <= 0) ? -1L : mb * 1024L * 1024L;
                        } catch (NumberFormatException ignored) {}
                    }
                    userManager.registerUser(u.trim(), pwd, quotaBytes);
                    refreshUsersTable();
                    log("Quản trị viên đã tạo tài khoản người dùng: " + u.trim());
                }
            }
        });

        btnSetQuota.addActionListener(e -> {
            int r = userTable.getSelectedRow();
            if (r == -1) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn 1 tài khoản để đặt hạn mức!", "Thông báo", JOptionPane.WARNING_MESSAGE);
                return;
            }
            String u = (String) userTableModel.getValueAt(r, 0);
            long currentQuota = userManager.getUserQuotaBytes(u);
            String defaultVal = (currentQuota <= 0) ? "-1" : String.valueOf(currentQuota / (1024L * 1024L));
            String input = JOptionPane.showInputDialog(this,
                    "Nhập hạn mức mới (MB) cho tài khoản '" + u + "'\n(Nhập -1 hoặc 0 để Không giới hạn):", defaultVal);
            if (input != null) {
                try {
                    long mb = Long.parseLong(input.trim());
                    long newQuota = (mb <= 0) ? -1L : mb * 1024L * 1024L;
                    userManager.setUserQuotaBytes(u, newQuota);
                    refreshUsersTable();
                    log("Đã cập nhật hạn mức Quota cho [" + u + "]: " + (newQuota <= 0 ? "Không giới hạn" : mb + " MB"));
                } catch (NumberFormatException ex) {
                    JOptionPane.showMessageDialog(this, "Giá trị MB không hợp lệ!", "Lỗi", JOptionPane.ERROR_MESSAGE);
                }
            }
        });

        btnSetPerms.addActionListener(e -> {
            int r = userTable.getSelectedRow();
            if (r == -1) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn 1 tài khoản để phân quyền!", "Thông báo", JOptionPane.WARNING_MESSAGE);
                return;
            }
            String u = (String) userTableModel.getValueAt(r, 0);
            if ("anonymous".equalsIgnoreCase(u)) {
                JOptionPane.showMessageDialog(this, "Tài khoản anonymous luôn cố định quyền Chỉ đọc (R).", "Thông báo", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            String currentPerms = userManager.getUserPermissions(u);
            String[] choices = {"RWD (Đọc / Ghi / Xóa)", "RW (Đọc / Ghi)", "R (Chỉ đọc)"};
            String sel = (String) JOptionPane.showInputDialog(this,
                    "Chọn quyền cho tài khoản '" + u + "' (Hiện tại: " + currentPerms + "):",
                    "Phân quyền người dùng", JOptionPane.QUESTION_MESSAGE, null, choices, choices[0]);
            if (sel != null) {
                String code = sel.split("\\s+")[0];
                userManager.setUserPermissions(u, code);
                refreshUsersTable();
                log("Đã cập nhật quyền cho [" + u + "]: " + code);
            }
        });

        btnDeleteUser.addActionListener(e -> {
            int r = userTable.getSelectedRow();
            if (r != -1) {
                String u = (String) userTableModel.getValueAt(r, 0);
                userManager.deleteUser(u);
                refreshUsersTable();
                log("Quản trị viên đã xóa tài khoản người dùng: " + u);
            }
        });

        btnClearLog.addActionListener(e -> logTextPane.setText(""));
        btnExportLog.addActionListener(e -> exportLogToFile());

        uptimeTimer = new javax.swing.Timer(1000, e -> updateUptime());
    }

    private void initDefaultUsers() {
        refreshUsersTable();
    }

    public void refreshUsersTable() {
        SwingUtilities.invokeLater(() -> {
            userTableModel.setRowCount(0);
            java.util.Map<String, Long> users = userManager.getAllUsersWithQuota();
            for (java.util.Map.Entry<String, Long> entry : users.entrySet()) {
                String u = entry.getKey();
                long quota = entry.getValue();
                long used = fileManager.getUserUsedSpace(u);
                String usedStr = client.model.FTPFile.formatSize(used);
                String quotaStr = (quota <= 0) ? "Không giới hạn" : client.model.FTPFile.formatSize(quota);
                String permCode = userManager.getUserPermissions(u);
                String permDisplay = switch (permCode) {
                    case "RWD" -> "RWD (Đọc / Ghi / Xóa)";
                    case "RW"  -> "RW (Đọc / Ghi)";
                    default    -> "R (Chỉ đọc)";
                };
                userTableModel.addRow(new Object[]{u, permDisplay, "src/server/storage/" + u, usedStr + " / " + quotaStr});
            }
        });
    }

    private void toggleServer() {
        if (serverInstance == null || !serverInstance.isRunning()) {
            int port = 2121;
            try { port = Integer.parseInt(txtPort.getText().trim()); } catch (Exception ignored) {}
            String storagePath = txtStorage.getText().trim();
            if (storagePath.isEmpty()) storagePath = Server.DEFAULT_STORAGE_PATH;
            fileManager = new FileManager(storagePath);
            serverInstance = new Server(port, this, userManager, fileManager);
            new Thread(() -> serverInstance.start()).start();

            btnStartStop.setText("Dung Server");
            btnStartStop.setSelected(true);
            lblStatus.setText("Trang thai: DANG CHAY (Cong " + port + ")");
            lblStatus.setForeground(client.view.AppColors.success());
            txtPort.setEnabled(false);
            txtStorage.setEnabled(false);
            serverStartTime = System.currentTimeMillis();
            uptimeTimer.start();
        } else {
            serverInstance.stop();
            btnStartStop.setText("Khoi chay Server");
            btnStartStop.setSelected(false);
            lblStatus.setText("Trang thai: DA DUNG");
            lblStatus.setForeground(client.view.AppColors.error());
            txtPort.setEnabled(true);
            txtStorage.setEnabled(true);
            clientTableModel.setRowCount(0);
            fileTableModel.setRowCount(0);
            uptimeTimer.stop();
            lblStatClients.setText("Clients online: 0");
        }
    }

    private void updateUptime() {
        if (serverStartTime <= 0) return;
        long sec = (System.currentTimeMillis() - serverStartTime) / 1000;
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        lblStatUptime.setText(String.format("Thời gian chạy: %02d:%02d:%02d", h, m, s));
    }

    private void exportLogToFile() {
        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("server_system_log.txt"));
        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            try (FileWriter w = new FileWriter(chooser.getSelectedFile())) {
                w.write(logTextPane.getText());
                JOptionPane.showMessageDialog(this, "Đã xuất file log thành công!", "Thông báo", JOptionPane.INFORMATION_MESSAGE);
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(this, "Lỗi khi lưu file: " + ex.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    // --- CÁC HÀM CÔNG KHAI TƯƠNG THÍCH HOÀN TOÀN VỚI CLIENTSESSION VÀ SERVER ---

    public void log(String message) {
        SwingUtilities.invokeLater(() -> {
            try {
                String filter = txtLogFilter.getText().trim();
                if (!filter.isEmpty() && !message.toLowerCase().contains(filter.toLowerCase())) {
                    return;
                }

                String time = new SimpleDateFormat("HH:mm:ss").format(new Date());
                String line = "[" + time + "] " + message + "\n";

                SimpleAttributeSet attr = new SimpleAttributeSet();
                if (message.contains("Loi") || message.contains("Error") || message.contains("that bai")) {
                    StyleConstants.setForeground(attr, client.view.AppColors.error());
                    StyleConstants.setBold(attr, true);
                } else if (message.contains("thanh cong") || message.contains("khoi dong")) {
                    StyleConstants.setForeground(attr, client.view.AppColors.success());
                } else if (message.contains("Client [")) {
                    StyleConstants.setForeground(attr, client.view.AppColors.accent());
                } else {
                    StyleConstants.setForeground(attr, client.view.AppColors.textSecondary());
                }
                logTextPane.setBackground(client.view.AppColors.logBg());

                logDoc.insertString(logDoc.getLength(), line, attr);
                logTextPane.setCaretPosition(logDoc.getLength());

                if (message.contains("đã tải lên") || message.contains("đã tải xuống")) {
                    transferCount++;
                    lblStatTransfers.setText("Tệp đã truyền: " + transferCount);
                }
            } catch (Exception ignored) {}
        });
    }

    public void addClient(String ip) {
        SwingUtilities.invokeLater(() -> {
            String time = new SimpleDateFormat("HH:mm:ss").format(new Date());
            clientTrafficMap.put(ip, new long[]{0L, 0L});
            clientTableModel.addRow(new Object[]{ip, "Chưa đăng nhập", "Online", "/", "None", "0 B / 0 B", time});
            updateOnlineClientCount();
        });
    }

    public void updateClientUser(String ip, String username) {
        SwingUtilities.invokeLater(() -> {
            // Xóa dòng Offline cũ của cùng username để không bị lặp nhiều dòng cho 1 tài khoản
            for (int i = clientTableModel.getRowCount() - 1; i >= 0; i--) {
                String rowIp = String.valueOf(clientTableModel.getValueAt(i, 0));
                String rowUser = String.valueOf(clientTableModel.getValueAt(i, 1));
                String rowStatus = String.valueOf(clientTableModel.getValueAt(i, 2));
                if (!rowIp.equals(ip) && username.equals(rowUser) && rowStatus.contains("Offline")) {
                    clientTableModel.removeRow(i);
                }
            }

            for (int i = 0; i < clientTableModel.getRowCount(); i++) {
                if (clientTableModel.getValueAt(i, 0).equals(ip)) {
                    clientTableModel.setValueAt(username, i, 1);
                    clientTableModel.setValueAt("Online (Logged In)", i, 2);
                    break;
                }
            }
            refreshUserFiles(username);
            updateOnlineClientCount();
        });
    }

    public void updateClientPath(String ip, String path) {
        SwingUtilities.invokeLater(() -> {
            for (int i = 0; i < clientTableModel.getRowCount(); i++) {
                if (clientTableModel.getValueAt(i, 0).equals(ip)) {
                    clientTableModel.setValueAt(path, i, 3);
                    break;
                }
            }
        });
    }

    public void updateClientLastCommand(String ip, String command) {
        SwingUtilities.invokeLater(() -> {
            for (int i = 0; i < clientTableModel.getRowCount(); i++) {
                if (clientTableModel.getValueAt(i, 0).equals(ip)) {
                    clientTableModel.setValueAt(command, i, 4);
                    break;
                }
            }
        });
    }

    public void addClientBytes(String ip, long sentBytes, long receivedBytes) {
        long[] stats = clientTrafficMap.computeIfAbsent(ip, k -> new long[]{0L, 0L});
        stats[0] += Math.max(0, sentBytes);
        stats[1] += Math.max(0, receivedBytes);
        totalServerBytes += Math.max(0, sentBytes) + Math.max(0, receivedBytes);

        String trafficStr = client.model.FTPFile.formatSize(stats[0]) + " / " + client.model.FTPFile.formatSize(stats[1]);
        String totalStr = client.model.FTPFile.formatSize(totalServerBytes);
        SwingUtilities.invokeLater(() -> {
            for (int i = 0; i < clientTableModel.getRowCount(); i++) {
                if (clientTableModel.getValueAt(i, 0).equals(ip)) {
                    clientTableModel.setValueAt(trafficStr, i, 5);
                    break;
                }
            }
            lblStatBandwidth.setText("Tổng dung lượng: " + totalStr);
        });
    }

    public void markClientStatus(String ip, String statusText) {
        SwingUtilities.invokeLater(() -> {
            for (int i = 0; i < clientTableModel.getRowCount(); i++) {
                if (clientTableModel.getValueAt(i, 0).equals(ip)) {
                    String current = String.valueOf(clientTableModel.getValueAt(i, 2));
                    if (!current.contains("Kicked")) {
                        clientTableModel.setValueAt(statusText, i, 2);
                    }
                    break;
                }
            }
            updateOnlineClientCount();
        });
    }

    public void removeClient(String ip) {
        // Giữ nguyên dòng và tên tài khoản, chỉ chuyển trạng thái sang Offline (chấm xám)
        markClientStatus(ip, "Offline");
    }

    private void updateOnlineClientCount() {
        int online = 0;
        for (int i = 0; i < clientTableModel.getRowCount(); i++) {
            String st = String.valueOf(clientTableModel.getValueAt(i, 2));
            if (st.contains("Online") || st.contains("Connected") || st.contains("Logged In")) {
                online++;
            }
        }
        lblStatClients.setText("Clients online: " + online);
    }

    public void refreshUserFiles(String username) {
        if (username == null || username.equals("Chưa đăng nhập")) {
            fileTableModel.setRowCount(0);
            lblUserStorageHeader.setText("Thư mục lưu trữ: Chưa đăng nhập");
            return;
        }

        SwingUtilities.invokeLater(() -> {
            File userHome = fileManager.getUserHomeDir(username);
            lblUserStorageHeader.setText("Thư mục lưu trữ của [" + username + "]: " + userHome.getAbsolutePath());
            fileTableModel.setRowCount(0);

            File[] files = userHome.listFiles();
            if (files != null) {
                for (File f : files) {
                    fileTableModel.addRow(new Object[]{
                            f.getName(),
                            f.isDirectory() ? "-" : client.model.FTPFile.formatSize(f.length()),
                            f.isDirectory() ? "Thư mục" : "Tập tin",
                            new SimpleDateFormat("dd/MM/yyyy HH:mm").format(new Date(f.lastModified()))
                    });
                }
            }
        });
    }

    public static void main(String[] args) {
        client.view.ThemeManager.loadSaved();
        SwingUtilities.invokeLater(() -> {
            ServerGUI gui = new ServerGUI();
            gui.setVisible(true);
        });
    }
}
