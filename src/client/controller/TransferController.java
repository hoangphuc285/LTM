package client.controller;

import client.model.FTPFile;
import client.model.TransferStatus;
import client.model.TransferTask;
import client.network.FTPCommand;
import client.network.FTPConnection;
import client.network.FTPErrorExplainer;
import client.network.FTPResponse;
import client.service.DirectoryService;
import client.service.FileTransferService;
import client.service.TransferManager;
import client.view.*;

import javax.swing.*;
import java.io.File;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Bộ điều phối nghiệp vụ Upload, Download, đệ quy thư mục nhiều cấp,
 * xử lý xung đột/Resume và thao tác file từ xa cho MainFrame.
 */
public class TransferController {
    private final JFrame owner;
    private final LoginPanel loginPanel;
    private final LocalFilePanel localFilePanel;
    private final RemoteFilePanel remoteFilePanel;
    private final TransferPanel transferPanel;

    private final Supplier<Boolean> isConnectedFn;
    private final Supplier<FTPConnection> mainConnFn;
    private final Supplier<FileTransferService> transferServiceFn;
    private final Supplier<DirectoryService> directoryServiceFn;
    private final Supplier<TransferManager> transferManagerFn;
    private final Supplier<List<FTPFile>> remoteFilesFn;
    private final Runnable refreshRemoteFn;
    private final Consumer<String> logFn;
    private final Consumer<Exception> errorFn;

    private int taskCounter = 1;
    private File currentLocalDownloadDir = new File(System.getProperty("user.dir"));

    public TransferController(
            JFrame owner,
            LoginPanel loginPanel,
            LocalFilePanel localFilePanel,
            RemoteFilePanel remoteFilePanel,
            TransferPanel transferPanel,
            Supplier<Boolean> isConnectedFn,
            Supplier<FTPConnection> mainConnFn,
            Supplier<FileTransferService> transferServiceFn,
            Supplier<DirectoryService> directoryServiceFn,
            Supplier<TransferManager> transferManagerFn,
            Supplier<List<FTPFile>> remoteFilesFn,
            Runnable refreshRemoteFn,
            Consumer<String> logFn,
            Consumer<Exception> errorFn) {
        this.owner = owner;
        this.loginPanel = loginPanel;
        this.localFilePanel = localFilePanel;
        this.remoteFilePanel = remoteFilePanel;
        this.transferPanel = transferPanel;
        this.isConnectedFn = isConnectedFn;
        this.mainConnFn = mainConnFn;
        this.transferServiceFn = transferServiceFn;
        this.directoryServiceFn = directoryServiceFn;
        this.transferManagerFn = transferManagerFn;
        this.remoteFilesFn = remoteFilesFn;
        this.refreshRemoteFn = refreshRemoteFn;
        this.logFn = logFn;
        this.errorFn = errorFn;
    }

    private String buildRemotePath(String fileName) {
        String cwd = remoteFilePanel.getCurrentPath();
        if (cwd == null || cwd.isEmpty() || "/".equals(cwd)) {
            return "/" + fileName;
        }
        return cwd.endsWith("/") ? cwd + fileName : cwd + "/" + fileName;
    }

    private long findRemoteFileSize(String name) {
        List<FTPFile> files = remoteFilesFn.get();
        if (files != null) {
            for (FTPFile f : files) {
                if (f.getName().equalsIgnoreCase(name)) {
                    return f.getSize();
                }
            }
        }
        return -1L;
    }

    private File getUniqueLocalFile(File file) {
        if (!file.exists()) return file;
        String name = file.getName();
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        int count = 1;
        File parent = file.getParentFile();
        File newFile;
        do {
            newFile = new File(parent, base + "(" + count + ")" + ext);
            count++;
        } while (newFile.exists());
        return newFile;
    }

    private String getUniqueRemoteName(String name) {
        List<FTPFile> files = remoteFilesFn.get();
        boolean exists = files != null && files.stream().anyMatch(f -> f.getName().equalsIgnoreCase(name));
        if (!exists) return name;

        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }

        int count = 1;
        String newName;
        do {
            newName = base + "(" + count + ")" + ext;
            String check = newName;
            boolean duplicate = files != null && files.stream().anyMatch(f -> f.getName().equalsIgnoreCase(check));
            if (!duplicate) break;
            count++;
        } while (count < 1000);

        return newName;
    }

    public void handleUpload() {
        if (!isConnectedFn.get()) return;
        File selectedFile = localFilePanel.getSelectedFile();
        if (selectedFile == null) {
            JOptionPane.showMessageDialog(owner, "Vui lòng chọn 1 mục ở bảng Cục bộ để Upload!");
            return;
        }
        handleUploadFile(selectedFile);
    }

    public void handleDropFilesToRemote(List<File> files) {
        if (!isConnectedFn.get() || files == null || files.isEmpty()) return;
        new Thread(() -> {
            for (File file : files) {
                if (file.exists()) {
                    handleUploadFile(file);
                }
            }
        }).start();
    }

    private void handleUploadFile(File selectedFile) {
        if (!isConnectedFn.get() || selectedFile == null) return;

        if (selectedFile.isDirectory()) {
            handleUploadFolder(selectedFile);
            return;
        }

        String remoteTargetName = selectedFile.getName();
        long existingRemoteSize = findRemoteFileSize(remoteTargetName);
        boolean alreadyExists = existingRemoteSize >= 0;
        long resumeOffset = 0;

        if (alreadyExists) {
            boolean canResume = existingRemoteSize > 0 && existingRemoteSize < selectedFile.length();
            FileConflictDialog dlg = new FileConflictDialog(
                    owner, selectedFile.getName(), existingRemoteSize, selectedFile.length(), canResume);
            dlg.setVisible(true);
            FileConflictDialog.ConflictAction action = dlg.getSelectedAction();
            if (action == FileConflictDialog.ConflictAction.CANCEL ||
                action == FileConflictDialog.ConflictAction.SKIP) {
                logFn.accept("Bỏ qua tải lên tệp: " + selectedFile.getName());
                return;
            } else if (action == FileConflictDialog.ConflictAction.RENAME) {
                remoteTargetName = getUniqueRemoteName(selectedFile.getName());
                logFn.accept("Tự động đổi tên tệp upload thành: " + remoteTargetName);
            } else if (action == FileConflictDialog.ConflictAction.RESUME && canResume) {
                resumeOffset = existingRemoteSize;
                logFn.accept("Tiếp tục upload từ byte " + resumeOffset + ": " + remoteTargetName);
            }
        }

        submitUploadTask(selectedFile, buildRemotePath(remoteTargetName), resumeOffset);
    }

    public void submitUploadTask(File localFile, String remoteFullPath) {
        submitUploadTask(localFile, remoteFullPath, 0);
    }

    public void submitUploadTask(File localFile, String remoteFullPath, long resumeOffset) {
        String taskId = "UP-" + (taskCounter++);
        TransferTask task = new TransferTask(taskId, TransferTask.Type.UPLOAD, localFile, remoteFullPath);
        if (resumeOffset > 0) {
            task.setResumeOffset(resumeOffset);
        }
        transferPanel.enqueueTask(task);
        logFn.accept("Bắt đầu tải lên: " + localFile.getName() + " -> " + task.getRemotePath());

        task.setListener(new TransferTask.TransferListener() {
            @Override
            public void onProgressUpdate(TransferTask t) {
                transferPanel.updateTask(t);
                transferPanel.updateProgress(
                        (int) t.getProgressPercentage(),
                        String.format("Đang Upload %s: %.1f%% (%s) [ETA: %s]",
                                t.getLocalFile().getName(),
                                t.getProgressPercentage(),
                                FTPFile.formatSpeed(t.getSpeedBytesPerSec()),
                                t.getETA()));
            }

            @Override
            public void onStatusChange(TransferTask t) {
                transferPanel.updateTask(t);
                if (t.getStatus() == TransferStatus.COMPLETED) {
                    String hashNote = (t.getChecksum() != null && t.getChecksum().length() >= 12)
                            ? " [SHA-256: " + t.getChecksum().substring(0, 12) + "... - " + t.getIntegrityStatus() + "]"
                            : "";
                    logFn.accept("Tải lên hoàn tất: " + t.getLocalFile().getName() + hashNote);
                    transferPanel.updateProgress(100, "Upload hoàn tất: " + t.getLocalFile().getName());
                    refreshRemoteFn.run();
                } else if (t.getStatus() == TransferStatus.FAILED) {
                    logFn.accept("Tải lên thất bại: " + t.getLocalFile().getName() + " (Lỗi: " + t.getErrorMessage() + ")");
                }
            }
        });

        transferManagerFn.get().submitTask(task);
    }

    public void handleUploadFolder(File folder) {
        if (!isConnectedFn.get() || folder == null || !folder.isDirectory()) return;

        String remoteBase = buildRemotePath(folder.getName());
        new Thread(() -> {
            try {
                logFn.accept("Chuẩn bị tải lên toàn bộ thư mục: " + folder.getName());
                uploadFolderRecursive(folder, remoteBase);
                SwingUtilities.invokeLater(refreshRemoteFn);
            } catch (Exception e) {
                logFn.accept("Lỗi khi tải lên thư mục: " + e.getMessage());
            }
        }).start();
    }

    private void uploadFolderRecursive(File localDir, String remoteFullDirPath) {
        try {
            directoryServiceFn.get().createDirectory(remoteFullDirPath);
        } catch (Exception ignored) {}

        File[] children = localDir.listFiles();
        if (children == null) return;

        for (File child : children) {
            if (child.isHidden()) continue;
            String childRemotePath = remoteFullDirPath + "/" + child.getName();
            if (child.isDirectory()) {
                uploadFolderRecursive(child, childRemotePath);
            } else {
                submitUploadTask(child, childRemotePath);
            }
        }
    }

    public void handleDownload() {
        if (!isConnectedFn.get()) return;

        String remoteFileName = remoteFilePanel.getSelectedFileName();
        if (remoteFileName == null || "..".equals(remoteFileName)) {
            JOptionPane.showMessageDialog(owner, "Vui lòng chọn 1 mục ở bảng Server để Download!");
            return;
        }

        if (remoteFilePanel.isSelectedDirectory()) {
            int confirm = JOptionPane.showConfirmDialog(owner,
                    "Bạn đã chọn thư mục \"" + remoteFileName + "\".\nBạn có muốn tải về toàn bộ thư mục này không?",
                    "Tải về thư mục", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (confirm == JOptionPane.YES_OPTION) {
                handleDownloadFolder(remoteFileName);
            }
            return;
        }

        JFileChooser chooser = new JFileChooser(currentLocalDownloadDir);
        chooser.setDialogTitle("Chọn nơi lưu file: " + remoteFileName);
        chooser.setSelectedFile(new File(currentLocalDownloadDir, remoteFileName));
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);

        int result = chooser.showSaveDialog(owner);
        if (result != JFileChooser.APPROVE_OPTION) return;

        File localDest = chooser.getSelectedFile();
        currentLocalDownloadDir = localDest.getParentFile();
        long remoteSize = findRemoteFileSize(remoteFileName);
        long resumeOffset = 0;

        if (localDest.exists()) {
            boolean canResume = localDest.length() > 0 && (remoteSize <= 0 || localDest.length() < remoteSize);
            FileConflictDialog dlg = new FileConflictDialog(
                    owner, localDest.getName(), localDest.length(), Math.max(0, remoteSize), canResume);
            dlg.setVisible(true);
            FileConflictDialog.ConflictAction action = dlg.getSelectedAction();
            if (action == FileConflictDialog.ConflictAction.CANCEL ||
                action == FileConflictDialog.ConflictAction.SKIP) {
                logFn.accept("Bỏ qua tải về tệp: " + remoteFileName);
                return;
            } else if (action == FileConflictDialog.ConflictAction.RENAME) {
                localDest = getUniqueLocalFile(localDest);
                logFn.accept("Tự động đổi tên tệp tải về thành: " + localDest.getName());
            } else if (action == FileConflictDialog.ConflictAction.RESUME && canResume) {
                resumeOffset = localDest.length();
                logFn.accept("Tiếp tục tải xuống từ byte " + resumeOffset + ": " + remoteFileName);
            }
        }

        submitDownloadTask(buildRemotePath(remoteFileName), localDest, resumeOffset);
    }

    public void handleDropRemoteItemToLocal(String remoteName, boolean isDir) {
        if (!isConnectedFn.get() || remoteName == null || remoteName.isEmpty() || "..".equals(remoteName)) return;

        File localTargetDir = localFilePanel.getCurrentDirectory();
        if (localTargetDir == null || !localTargetDir.exists()) {
            localTargetDir = new File(System.getProperty("user.dir"));
        }

        if (isDir) {
            File targetFolder = new File(localTargetDir, remoteName);
            targetFolder.mkdirs();
            startDownloadFolderTask(buildRemotePath(remoteName), targetFolder);
        } else {
            File localDest = new File(localTargetDir, remoteName);
            long remoteSize = findRemoteFileSize(remoteName);
            long resumeOffset = 0;
            if (localDest.exists()) {
                boolean canResume = localDest.length() > 0 && (remoteSize <= 0 || localDest.length() < remoteSize);
                FileConflictDialog dlg = new FileConflictDialog(
                        owner, localDest.getName(), localDest.length(), Math.max(0, remoteSize), canResume);
                dlg.setVisible(true);
                FileConflictDialog.ConflictAction action = dlg.getSelectedAction();
                if (action == FileConflictDialog.ConflictAction.CANCEL ||
                    action == FileConflictDialog.ConflictAction.SKIP) return;
                if (action == FileConflictDialog.ConflictAction.RENAME) {
                    localDest = getUniqueLocalFile(localDest);
                } else if (action == FileConflictDialog.ConflictAction.RESUME && canResume) {
                    resumeOffset = localDest.length();
                }
            }
            submitDownloadTask(buildRemotePath(remoteName), localDest, resumeOffset);
        }
    }

    public void submitDownloadTask(String remoteFullPath, File localDest) {
        submitDownloadTask(remoteFullPath, localDest, 0);
    }

    public void submitDownloadTask(String remoteFullPath, File localDest, long resumeOffset) {
        String taskId = "DOWN-" + (taskCounter++);
        TransferTask task = new TransferTask(taskId, TransferTask.Type.DOWNLOAD, localDest, remoteFullPath);
        if (resumeOffset > 0) {
            task.setResumeOffset(resumeOffset);
        }
        transferPanel.enqueueTask(task);
        logFn.accept("Bắt đầu tải xuống: " + remoteFullPath + " -> " + localDest.getAbsolutePath());

        task.setListener(new TransferTask.TransferListener() {
            @Override
            public void onProgressUpdate(TransferTask t) {
                transferPanel.updateTask(t);
                transferPanel.updateProgress(
                        (int) t.getProgressPercentage(),
                        String.format("Đang Download %s: %.1f%% (%s) [ETA: %s]",
                                t.getRemoteFileName(),
                                t.getProgressPercentage(),
                                FTPFile.formatSpeed(t.getSpeedBytesPerSec()),
                                t.getETA()));
            }

            @Override
            public void onStatusChange(TransferTask t) {
                transferPanel.updateTask(t);
                if (t.getStatus() == TransferStatus.COMPLETED) {
                    String hashNote = (t.getChecksum() != null && t.getChecksum().length() >= 12)
                            ? " [SHA-256: " + t.getChecksum().substring(0, 12) + "... - " + t.getIntegrityStatus() + "]"
                            : "";
                    logFn.accept("Tải xuống hoàn tất: " + t.getRemoteFileName() + hashNote);
                    transferPanel.updateProgress(100, "Download hoàn tất: " + t.getRemoteFileName());
                    localFilePanel.loadDirectory(localDest.getParentFile());
                } else if (t.getStatus() == TransferStatus.FAILED) {
                    logFn.accept("Tải xuống thất bại: " + t.getRemoteFileName() + " (Lỗi: " + t.getErrorMessage() + ")");
                }
            }
        });

        transferManagerFn.get().submitTask(task);
    }

    public void handleDownloadFolder(String remoteFolderName) {
        if (!isConnectedFn.get() || remoteFolderName == null) return;

        JFileChooser chooser = new JFileChooser(currentLocalDownloadDir);
        chooser.setDialogTitle("Chọn thư mục lưu về cho: " + remoteFolderName);
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);

        int result = chooser.showSaveDialog(owner);
        if (result != JFileChooser.APPROVE_OPTION) return;

        File targetParentDir = chooser.getSelectedFile();
        File localFolder = new File(targetParentDir, remoteFolderName);
        localFolder.mkdirs();

        startDownloadFolderTask(buildRemotePath(remoteFolderName), localFolder);
    }

    public void startDownloadFolderTask(String remoteFullFolderPath, File localFolder) {
        new Thread(() -> {
            FTPConnection helperConn = new FTPConnection();
            try {
                helperConn.connect(loginPanel.getHost(), loginPanel.getPort());
                if (loginPanel.isUseTls()) {
                    helperConn.upgradeToTLS();
                }
                FTPResponse uResp = helperConn.sendCommand(FTPCommand.USER, loginPanel.getUsername());
                if (uResp.getCode() != 331 && !uResp.isSuccess()) {
                    logFn.accept("Lỗi xác thực khi tải thư mục: " + FTPErrorExplainer.explainLoginError(uResp, loginPanel.getUsername()));
                    return;
                }
                FTPResponse pResp = helperConn.sendCommand(FTPCommand.PASS, loginPanel.getPassword());
                if (!pResp.isSuccess()) {
                    logFn.accept("Lỗi xác thực khi tải thư mục: " + FTPErrorExplainer.explainLoginError(pResp, loginPanel.getUsername()));
                    return;
                }
                helperConn.negotiateCapabilities();

                logFn.accept("Bắt đầu tải về toàn bộ thư mục: " + remoteFullFolderPath);
                downloadFolderRecursive(helperConn, remoteFullFolderPath, localFolder);
                logFn.accept("Đã xếp hàng đợi tải về thư mục: " + remoteFullFolderPath);
            } catch (Exception e) {
                logFn.accept("Lỗi tải về thư mục đệ quy: " + FTPErrorExplainer.explainException(loginPanel.getHost(), loginPanel.getPort(), e));
            } finally {
                helperConn.disconnect();
            }
        }).start();
    }

    private void downloadFolderRecursive(FTPConnection conn, String remoteFullFolderPath, File localDir) {
        try {
            FTPResponse cwdRes = conn.sendCommand(FTPCommand.CWD, remoteFullFolderPath);
            if (!cwdRes.isSuccess()) {
                logFn.accept("Không thể mở thư mục từ xa: " + remoteFullFolderPath);
                return;
            }
            FileTransferService helperTransfer = new FileTransferService(conn);
            List<FTPFile> subFiles = helperTransfer.listFiles();

            for (FTPFile item : subFiles) {
                String childRemoteFullPath = "/".equals(remoteFullFolderPath)
                        ? "/" + item.getName()
                        : remoteFullFolderPath + "/" + item.getName();

                if (item.isDirectory()) {
                    File subLocalDir = new File(localDir, item.getName());
                    subLocalDir.mkdirs();
                    downloadFolderRecursive(conn, childRemoteFullPath, subLocalDir);
                } else {
                    File localDest = new File(localDir, item.getName());
                    if (localDest.exists()) {
                        localDest = getUniqueLocalFile(localDest);
                    }
                    submitDownloadTask(childRemoteFullPath, localDest);
                }
            }
        } catch (Exception e) {
            logFn.accept("Lỗi duyệt thư mục remote: " + e.getMessage());
        }
    }

    public void handleRemoteViewEdit(String remoteFileName) {
        if (!isConnectedFn.get() || remoteFileName == null) return;

        logFn.accept("Đang tải tạm tập tin để xem/sửa: " + remoteFileName);
        new Thread(() -> {
            try {
                File tempDir = new File(System.getProperty("java.io.tmpdir"), "ftp_preview_cache");
                if (!tempDir.exists()) tempDir.mkdirs();
                File tempFile = new File(tempDir, remoteFileName);

                boolean success = transferServiceFn.get().downloadFile(remoteFileName, tempFile);
                if (success) {
                    SwingUtilities.invokeLater(() -> {
                        FileEditorDialog dialog = new FileEditorDialog(owner, tempFile, true, remoteFileName);
                        dialog.setOnSaveRemoteCallback(savedFile -> {
                            logFn.accept("Đang cập nhật tệp vừa sửa lên máy chủ: " + remoteFileName);
                            new Thread(() -> {
                                try {
                                    boolean upSuccess = transferServiceFn.get().uploadFile(savedFile, remoteFileName);
                                    if (upSuccess) {
                                        logFn.accept("Cập nhật tệp thành công lên máy chủ: " + remoteFileName);
                                        refreshRemoteFn.run();
                                        SwingUtilities.invokeLater(() ->
                                                JOptionPane.showMessageDialog(owner, "Đã lưu và tải lên máy chủ thành công!", "Thông báo", JOptionPane.INFORMATION_MESSAGE));
                                    } else {
                                        logFn.accept("Cập nhật tệp thất bại lên máy chủ!");
                                    }
                                } catch (Exception ex) {
                                    logFn.accept("Lỗi khi tải tệp cập nhật lên máy chủ: " + ex.getMessage());
                                }
                            }).start();
                        });
                        dialog.setVisible(true);
                    });
                } else {
                    SwingUtilities.invokeLater(() ->
                            JOptionPane.showMessageDialog(owner, "Không thể tải tệp tạm để xem!", "Lỗi", JOptionPane.ERROR_MESSAGE));
                }
            } catch (Exception ex) {
                logFn.accept("Lỗi khi xem/sửa tập tin: " + ex.getMessage());
            }
        }).start();
    }

    public void handleRemoteProperties(String fileName) {
        if (!isConnectedFn.get() || fileName == null) return;

        List<FTPFile> files = remoteFilesFn.get();
        FTPFile target = (files != null) ? files.stream()
                .filter(f -> f.getName().equalsIgnoreCase(fileName))
                .findFirst()
                .orElse(null) : null;

        long size = (target != null) ? target.getSize() : 0;
        long lastMod = (target != null) ? target.getLastModified() : 0;
        boolean isDir = (target != null) && target.isDirectory();
        String fullPath = buildRemotePath(fileName);

        FilePropertiesDialog dialog = new FilePropertiesDialog(owner, fileName, fullPath, size, lastMod, isDir, true);
        dialog.setOnChmodCallback((mode, name) -> new Thread(() -> {
            try {
                FTPConnection conn = mainConnFn.get();
                FTPResponse res;
                synchronized (conn) {
                    res = conn.sendCommand(FTPCommand.SITE, "CHMOD " + mode + " " + name);
                }
                logFn.accept("SITE CHMOD: " + res.getMessage());
                SwingUtilities.invokeLater(() -> {
                    if (res.isSuccess()) {
                        JOptionPane.showMessageDialog(owner, "Đổi quyền thành công (" + mode + ") cho " + name, "Thông báo", JOptionPane.INFORMATION_MESSAGE);
                    } else {
                        JOptionPane.showMessageDialog(owner, "Đổi quyền thất bại: " + res.getMessage(), "Lỗi", JOptionPane.ERROR_MESSAGE);
                    }
                });
            } catch (Exception ex) {
                errorFn.accept(ex);
            }
        }).start());
        dialog.setVisible(true);
    }

    public void handleOpenSearchDialog() {
        if (!isConnectedFn.get()) return;

        SearchDialog dialog = new SearchDialog(
                owner,
                loginPanel.getHost(),
                loginPanel.getPort(),
                loginPanel.getUsername(),
                loginPanel.getPassword(),
                remoteFilePanel.getCurrentPath(),
                loginPanel.isUseTls()
        );

        dialog.setOnNavigateCallback(targetDir -> new Thread(() -> {
            try {
                FTPConnection conn = mainConnFn.get();
                FTPResponse res;
                synchronized (conn) {
                    res = conn.sendCommand(FTPCommand.CWD, targetDir);
                }
                if (res.isSuccess()) {
                    refreshRemoteFn.run();
                }
            } catch (Exception ex) {
                errorFn.accept(ex);
            }
        }).start());

        dialog.setOnDownloadItemCallback((remotePath, isDir) -> {
            String fileName = remotePath.contains("/") ? remotePath.substring(remotePath.lastIndexOf('/') + 1) : remotePath;
            if (isDir) {
                File targetFolder = new File(currentLocalDownloadDir, fileName);
                targetFolder.mkdirs();
                startDownloadFolderTask(remotePath, targetFolder);
            } else {
                File localDest = new File(currentLocalDownloadDir, fileName);
                if (localDest.exists()) {
                    localDest = getUniqueLocalFile(localDest);
                }
                submitDownloadTask(remotePath, localDest);
            }
        });

        dialog.setVisible(true);
    }
}
