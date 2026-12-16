package client.view;

import client.controller.TransferController;
import client.model.FTPFile;
import client.network.FTPCommand;
import client.network.FTPConnection;
import client.network.FTPErrorExplainer;
import client.network.FTPResponse;
import client.service.DirectoryService;
import client.service.FileTransferService;
import client.service.TransferManager;

import javax.swing.*;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;

public class MainFrame extends JFrame {
    private final LoginPanel loginPanel = new LoginPanel();
    private final ProtocolLogPanel logPanel = new ProtocolLogPanel();
    private final LocalFilePanel localFilePanel = new LocalFilePanel();
    private final RemoteFilePanel remoteFilePanel = new RemoteFilePanel();
    private final TransferPanel transferPanel = new TransferPanel();

    private final JLabel lblConnectionStatus = new JLabel("Trạng thái: Chưa kết nối");
    private final JToggleButton btnModeToggle = new JToggleButton("Che do: PASV");
    private final JToggleButton btnThemeToggle = new JToggleButton("Giao dien Toi");

    private FTPConnection mainConnection;
    private FileTransferService transferService;
    private TransferManager transferManager;
    private DirectoryService directoryService;
    private boolean isRefreshing = false;

    private List<FTPFile> currentRemoteFiles = new ArrayList<>();
    private final javax.swing.Timer keepAliveTimer;
    private final TransferController transferController;

    public MainFrame() {
        setTitle("Java FTP Client (FileZilla Style)");
        setSize(1100, 750);
        setMinimumSize(new Dimension(880, 600));
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLocationRelativeTo(null);
        setLayout(new BorderLayout(4, 4));

        JPanel northPanel = new JPanel(new BorderLayout(3, 3));
        northPanel.add(loginPanel, BorderLayout.NORTH);
        northPanel.add(logPanel, BorderLayout.CENTER);
        add(northPanel, BorderLayout.NORTH);

        JSplitPane splitPanels = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, localFilePanel, remoteFilePanel);
        splitPanels.setResizeWeight(0.5);

        JSplitPane mainSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, splitPanels, transferPanel);
        mainSplit.setResizeWeight(0.72);
        add(mainSplit, BorderLayout.CENTER);

        JPanel statusBar = new JPanel(new BorderLayout(10, 0));
        statusBar.setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));
        statusBar.add(lblConnectionStatus, BorderLayout.WEST);

        JPanel statusEast = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        statusEast.add(new JLabel("Kieu: Binary (I)"));
        statusEast.add(btnModeToggle);
        statusEast.add(btnThemeToggle);
        statusBar.add(statusEast, BorderLayout.EAST);
        add(statusBar, BorderLayout.SOUTH);

        transferController = new TransferController(
                this,
                loginPanel,
                localFilePanel,
                remoteFilePanel,
                transferPanel,
                this::isConnected,
                () -> mainConnection,
                () -> transferService,
                () -> directoryService,
                () -> transferManager,
                () -> currentRemoteFiles,
                this::refreshRemoteFiles,
                this::appendLog,
                this::showConnectionError
        );

        setupGlobalShortcuts();
        initListeners();

        keepAliveTimer = new javax.swing.Timer(10000, e -> {
            if (mainConnection != null && mainConnection.isConnected()) {
                new Thread(() -> {
                    try {
                        synchronized (mainConnection) {
                            if (mainConnection.isConnected() && !isRefreshing) {
                                mainConnection.sendCommand(FTPCommand.NOOP, null);
                            }
                        }
                    } catch (Exception ex) {
                        handleForcedDisconnect("Mất kết nối tới máy chủ: " + ex.getMessage());
                    }
                }).start();
            }
        });

        appendLog("Sẵn sàng. Nhập thông tin và bấm 'Kết nối nhanh' để bắt đầu.");
    }

    private void setupGlobalShortcuts() {
        getRootPane().registerKeyboardAction(e -> remoteFilePanel.focusPathField(),
                KeyStroke.getKeyStroke(KeyEvent.VK_L, KeyEvent.CTRL_DOWN_MASK), JComponent.WHEN_IN_FOCUSED_WINDOW);
    }

    private void initListeners() {
        btnThemeToggle.setSelected(AppColors.isDark());
        btnThemeToggle.setText(AppColors.isDark() ? "Giao dien Sang" : "Giao dien Toi");
        btnThemeToggle.addActionListener(e -> {
            boolean dark = btnThemeToggle.isSelected();
            btnThemeToggle.setText(dark ? "Giao dien Sang" : "Giao dien Toi");
            ThemeManager.toggle(dark);
            logPanel.applyTheme();
            SwingUtilities.updateComponentTreeUI(this);
        });

        btnModeToggle.addActionListener(e -> {
            boolean active = btnModeToggle.isSelected();
            btnModeToggle.setText(active ? "Che do: PORT (Active)" : "Che do: PASV");
            if (transferService != null) transferService.setActiveMode(active);
            if (transferManager != null) transferManager.setActiveMode(active);
            appendLog("Đã chuyển chế độ truyền dữ liệu sang: " + (active ? "Active (PORT)" : "Passive (PASV)"));
        });

        transferPanel.setOnCancelTaskCallback(taskId -> {
            if (transferManager != null) {
                transferManager.cancelTaskById(taskId);
                appendLog("Đã yêu cầu hủy tác vụ: " + taskId);
            }
        });

        transferPanel.setOnPauseResumeTaskCallback(taskId -> {
            if (transferManager != null && transferManager.pauseOrResumeTaskById(taskId)) {
                appendLog("Đã chuyển trạng thái Tạm dừng / Tiếp tục cho tác vụ: " + taskId);
            }
        });

        transferPanel.setOnRetryTaskCallback(taskId -> {
            if (transferManager != null && transferManager.retryTaskById(taskId)) {
                appendLog("Đang thử lại tác vụ: " + taskId);
            }
        });

        loginPanel.setConnectAction(e -> handleConnectDisconnect());

        loginPanel.getBtnSiteManager().addActionListener(e -> {
            SiteManagerDialog dialog = new SiteManagerDialog(this);
            dialog.setOnConnectCallback(site -> {
                loginPanel.applySite(site);
                loginPanel.triggerConnect();
            });
            dialog.setVisible(true);
        });

        localFilePanel.getBtnUpload().addActionListener(e -> transferController.handleUpload());
        remoteFilePanel.getBtnDownload().addActionListener(e -> transferController.handleDownload());
        remoteFilePanel.setOnRefreshCallback(this::refreshRemoteFiles);

        localFilePanel.setOnUploadFolderCallback(transferController::handleUploadFolder);
        remoteFilePanel.setOnDownloadFolderCallback(transferController::handleDownloadFolder);

        remoteFilePanel.setOnDropLocalFilesCallback(transferController::handleDropFilesToRemote);
        localFilePanel.setOnDropRemoteItemCallback(transferController::handleDropRemoteItemToLocal);

        remoteFilePanel.setOnViewEditCallback(transferController::handleRemoteViewEdit);
        remoteFilePanel.setOnPropertiesCallback(transferController::handleRemoteProperties);
        remoteFilePanel.setOnSearchCallback(transferController::handleOpenSearchDialog);

        remoteFilePanel.getBtnBookmarks().addActionListener(e -> JOptionPane.showMessageDialog(
                this,
                "Đường dẫn hiện tại: " + remoteFilePanel.getCurrentPath() + "\nĐã lưu vào danh sách đánh dấu nhanh!",
                "Dấu trang",
                JOptionPane.INFORMATION_MESSAGE));

        remoteFilePanel.setOnNavigateCallback(targetPath -> {
            if (!isConnected()) return;
            new Thread(() -> {
                try {
                    FTPResponse res;
                    synchronized (mainConnection) {
                        res = mainConnection.sendCommand(FTPCommand.CWD, targetPath);
                    }
                    if (res.isSuccess()) {
                        refreshRemoteFiles();
                    } else {
                        String detail = FTPErrorExplainer.explain(res);
                        appendLog("Không thể chuyển thư mục '" + targetPath + "': " + detail);
                        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                MainFrame.this, detail, "Lỗi chuyển thư mục", JOptionPane.ERROR_MESSAGE));
                    }
                } catch (Exception ex) {
                    showConnectionError(ex);
                }
            }).start();
        });

        remoteFilePanel.getBtnUp().addActionListener(e -> {
            if (!isConnected()) return;
            new Thread(() -> {
                try {
                    FTPResponse res;
                    synchronized (mainConnection) {
                        res = mainConnection.sendCommand(FTPCommand.CDUP, null);
                    }
                    if (res.isSuccess()) {
                        refreshRemoteFiles();
                    } else {
                        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                this, "Đã ở thư mục gốc!", "Thông báo", JOptionPane.INFORMATION_MESSAGE));
                    }
                } catch (Exception ex) {
                    showConnectionError(ex);
                }
            }).start();
        });

        remoteFilePanel.getBtnNewFolder().addActionListener(e -> {
            if (!isConnected()) return;
            String folderName = JOptionPane.showInputDialog(this, "Nhập tên thư mục mới:", "Tạo Thư Mục Máy Chủ", JOptionPane.PLAIN_MESSAGE);
            if (folderName != null && !folderName.trim().isEmpty()) {
                new Thread(() -> {
                    try {
                        boolean ok;
                        synchronized (mainConnection) {
                            ok = directoryService.createDirectory(folderName.trim());
                        }
                        if (ok) {
                            refreshRemoteFiles();
                        } else {
                            String err = directoryService.getLastError();
                            appendLog("Tạo thư mục thất bại: " + err);
                            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                    this, err, "Lỗi tạo thư mục", JOptionPane.ERROR_MESSAGE));
                        }
                    } catch (Exception ex) {
                        showConnectionError(ex);
                    }
                }).start();
            }
        });

        remoteFilePanel.getBtnDelete().addActionListener(e -> {
            if (!isConnected()) return;
            String selected = remoteFilePanel.getSelectedFileName();
            if (selected == null || "..".equals(selected)) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn một mục để xóa!");
                return;
            }
            boolean isDir = remoteFilePanel.isSelectedDirectory();
            int confirm = JOptionPane.showConfirmDialog(this,
                    "Bạn có chắc chắn muốn xóa " + (isDir ? "thư mục" : "tệp") + " '" + selected + "'?",
                    "Xác nhận xóa", JOptionPane.YES_NO_OPTION);
            if (confirm == JOptionPane.YES_OPTION) {
                new Thread(() -> {
                    try {
                        boolean ok;
                        synchronized (mainConnection) {
                            ok = isDir ? directoryService.deleteDirectory(selected) : directoryService.deleteFile(selected);
                        }
                        if (ok) {
                            refreshRemoteFiles();
                        } else {
                            String err = directoryService.getLastError();
                            appendLog("Xóa thất bại: " + err);
                            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                    this, err, "Lỗi xóa dữ liệu", JOptionPane.ERROR_MESSAGE));
                        }
                    } catch (Exception ex) {
                        showConnectionError(ex);
                    }
                }).start();
            }
        });

        remoteFilePanel.getBtnRename().addActionListener(e -> {
            if (!isConnected()) return;
            String selected = remoteFilePanel.getSelectedFileName();
            if (selected == null || "..".equals(selected)) {
                JOptionPane.showMessageDialog(this, "Vui lòng chọn một mục để đổi tên!");
                return;
            }
            String newName = JOptionPane.showInputDialog(this, "Nhập tên mới cho '" + selected + "':", selected);
            if (newName != null && !newName.trim().isEmpty() && !newName.trim().equals(selected)) {
                new Thread(() -> {
                    try {
                        boolean ok;
                        synchronized (mainConnection) {
                            ok = directoryService.rename(selected, newName.trim());
                        }
                        if (ok) {
                            refreshRemoteFiles();
                        } else {
                            String err = directoryService.getLastError();
                            appendLog("Đổi tên thất bại: " + err);
                            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                    this, err, "Lỗi đổi tên", JOptionPane.ERROR_MESSAGE));
                        }
                    } catch (Exception ex) {
                        showConnectionError(ex);
                    }
                }).start();
            }
        });
    }

    public void appendLog(String message) {
        logPanel.appendLog(message);
    }

    private boolean isConnected() {
        if (mainConnection == null || !mainConnection.isConnected()) {
            JOptionPane.showMessageDialog(this, "Vui lòng kết nối đến FTP Server trước!", "Chưa kết nối", JOptionPane.WARNING_MESSAGE);
            return false;
        }
        return true;
    }

    private void handleForcedDisconnect(String reason) {
        if (keepAliveTimer != null) keepAliveTimer.stop();
        if (transferManager != null) transferManager.shutdown();
        mainConnection = null;
        SwingUtilities.invokeLater(() -> {
            loginPanel.setConnectedState(false);
            remoteFilePanel.updateFileList(null);
            remoteFilePanel.setCurrentPath("/");
            transferPanel.updateProgress(0, "Đã mất kết nối: " + reason);
            lblConnectionStatus.setText("Trạng thái: Đã ngắt kết nối");
            lblConnectionStatus.setForeground(Color.RED);
            JOptionPane.showMessageDialog(this,
                    "Phiên kết nối đã bị ngắt!\nNguyên nhân: " + reason,
                    "Ngắt kết nối", JOptionPane.WARNING_MESSAGE);
        });
    }

    private void showConnectionError(Exception ex) {
        String detail = FTPErrorExplainer.explainException(loginPanel.getHost(), loginPanel.getPort(), ex);
        appendLog("Lỗi kết nối: " + detail);
        if (mainConnection == null || !mainConnection.isConnected()) {
            handleForcedDisconnect(detail);
            return;
        }
        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                this,
                detail,
                "Lỗi kết nối",
                JOptionPane.ERROR_MESSAGE));
    }

    private void handleConnectDisconnect() {
        if (keepAliveTimer != null) keepAliveTimer.stop();
        if (mainConnection != null && mainConnection.isConnected()) {
            new Thread(() -> {
                mainConnection.disconnect();
                if (transferManager != null) transferManager.shutdown();
                SwingUtilities.invokeLater(() -> {
                    loginPanel.setConnectedState(false);
                    remoteFilePanel.updateFileList(null);
                    remoteFilePanel.setCurrentPath("/");
                    transferPanel.updateProgress(0, "Đã ngắt kết nối.");
                    lblConnectionStatus.setText("Trạng thái: Chưa kết nối");
                    lblConnectionStatus.setForeground(Color.DARK_GRAY);
                });
            }).start();
        } else {
            String host = loginPanel.getHost();
            int port = loginPanel.getPort();
            String user = loginPanel.getUsername();
            String pass = loginPanel.getPassword();

            loginPanel.setConnectingState(true);
            transferPanel.updateProgress(0, "Đang kết nối đến " + host + ":" + port + " ...");

            new Thread(() -> {
                try {
                    FTPConnection conn = new FTPConnection();
                    conn.setLogListener(this::appendLog);

                    conn.connect(host, port);
                    if (loginPanel.isUseTls()) {
                        conn.upgradeToTLS();
                    }
                    FTPResponse userResp = conn.sendCommand(FTPCommand.USER, user);
                    if (userResp.getCode() != 331 && !userResp.isSuccess()) {
                        conn.disconnect();
                        String reason = FTPErrorExplainer.explainLoginError(userResp, user);
                        appendLog("Đăng nhập thất bại: " + reason.replace('\n', ' '));
                        SwingUtilities.invokeLater(() -> {
                            loginPanel.setConnectingState(false);
                            JOptionPane.showMessageDialog(this, reason, "Xác thực thất bại", JOptionPane.ERROR_MESSAGE);
                            transferPanel.updateProgress(0, "Đăng nhập thất bại: " + userResp.getMessage());
                            lblConnectionStatus.setText("Trạng thái: Đăng nhập thất bại");
                            lblConnectionStatus.setForeground(Color.RED);
                        });
                        return;
                    }

                    FTPResponse passResp = conn.sendCommand(FTPCommand.PASS, pass);

                    if (passResp.isSuccess()) {
                        conn.setDisconnectListener(this::handleForcedDisconnect);
                        conn.negotiateCapabilities();
                        mainConnection = conn;
                        transferService = new FileTransferService(mainConnection);
                        transferService.setActiveMode(btnModeToggle.isSelected());
                        directoryService = new DirectoryService(mainConnection);
                        transferManager = new TransferManager(mainConnection, host, port);
                        transferManager.setActiveMode(btnModeToggle.isSelected());
                        transferManager.setUseTls(loginPanel.isUseTls());

                        if (keepAliveTimer != null) keepAliveTimer.start();

                        String protoLabel = loginPanel.isUseTls() ? "FTPS (TLS)" : "FTP";
                        SwingUtilities.invokeLater(() -> {
                            loginPanel.setConnectedState(true);
                            transferPanel.updateProgress(0, "Đã kết nối [" + protoLabel + "] đến " + host + " với tài khoản " + user);
                            lblConnectionStatus.setText("Đã kết nối [" + protoLabel + "]: " + host + ":" + port + " (" + user + ")");
                            lblConnectionStatus.setForeground(new Color(34, 139, 34));
                        });
                        refreshRemoteFiles();
                    } else {
                        conn.disconnect();
                        String reason = FTPErrorExplainer.explainLoginError(passResp, user);
                        appendLog("Đăng nhập thất bại: " + reason.replace('\n', ' '));
                        SwingUtilities.invokeLater(() -> {
                            loginPanel.setConnectingState(false);
                            JOptionPane.showMessageDialog(this, reason, "Xác thực thất bại", JOptionPane.ERROR_MESSAGE);
                            transferPanel.updateProgress(0, "Đăng nhập thất bại: " + passResp.getMessage());
                            lblConnectionStatus.setText("Trạng thái: Đăng nhập thất bại");
                            lblConnectionStatus.setForeground(Color.RED);
                        });
                    }
                } catch (Exception ex) {
                    String reason = FTPErrorExplainer.explainException(host, port, ex);
                    appendLog("Lỗi kết nối: " + reason.replace('\n', ' '));
                    SwingUtilities.invokeLater(() -> {
                        loginPanel.setConnectingState(false);
                        JOptionPane.showMessageDialog(this, reason, "Lỗi kết nối", JOptionPane.ERROR_MESSAGE);
                        transferPanel.updateProgress(0, "Kết nối thất bại.");
                        lblConnectionStatus.setText("Trạng thái: Lỗi kết nối");
                        lblConnectionStatus.setForeground(Color.RED);
                    });
                }
            }).start();
        }
    }

    private void refreshRemoteFiles() {
        synchronized (this) {
            if (isRefreshing) return;
            isRefreshing = true;
        }

        new Thread(() -> {
            try {
                synchronized (mainConnection) {
                    FTPResponse pwdRes = mainConnection.sendCommand(FTPCommand.PWD, null);
                    if (pwdRes.isSuccess()) {
                        String msg = pwdRes.getMessage();
                        int firstQuote = msg.indexOf('"');
                        int lastQuote = msg.lastIndexOf('"');
                        if (firstQuote != -1 && lastQuote > firstQuote) {
                            String currentPwd = msg.substring(firstQuote + 1, lastQuote);
                            SwingUtilities.invokeLater(() -> remoteFilePanel.setCurrentPath(currentPwd));
                        }
                    }

                    List<FTPFile> files = transferService.listFiles();
                    this.currentRemoteFiles = (files != null) ? files : new ArrayList<>();
                    SwingUtilities.invokeLater(() -> remoteFilePanel.updateFileList(files));
                }
            } catch (Exception e) {
                appendLog("Lỗi khi tải danh sách tệp từ máy chủ: " + e.getMessage());
            } finally {
                synchronized (this) {
                    isRefreshing = false;
                }
            }
        }).start();
    }
}
