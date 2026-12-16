package client.service;

import client.model.TransferStatus;
import client.model.TransferTask;
import client.network.FTPCommand;
import client.network.FTPConnection;
import client.network.FTPErrorExplainer;
import client.network.FTPResponse;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TransferManager {
    private final ExecutorService threadPool;
    private final List<TransferTask> taskList;
    private final FTPConnection sharedConnection;
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private volatile boolean activeMode = false;
    private volatile boolean useTls = false;

    public TransferManager(FTPConnection sharedConnection, String host, int port) {
        this.threadPool = Executors.newSingleThreadExecutor();
        this.taskList = Collections.synchronizedList(new ArrayList<>());
        this.sharedConnection = sharedConnection;
        this.host = host;
        this.port = port;
        this.username = null;
        this.password = null;
    }

    public TransferManager(int maxConcurrentTransfers, String host, int port, String username, String password) {
        this.threadPool = Executors.newFixedThreadPool(maxConcurrentTransfers);
        this.taskList = Collections.synchronizedList(new ArrayList<>());
        this.sharedConnection = null;
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
    }

    public void setActiveMode(boolean activeMode) {
        this.activeMode = activeMode;
    }

    public void setUseTls(boolean useTls) {
        this.useTls = useTls;
    }

    public void submitTask(TransferTask task) {
        taskList.add(task);
        threadPool.submit(() -> executeTask(task));
    }

    private void executeTask(TransferTask task) {
        if (task.getStatus() == TransferStatus.CANCELLED || task.getStatus() == TransferStatus.PAUSED) {
            return;
        }

        if (sharedConnection != null) {
            executeOnSharedConnection(task);
            return;
        }

        FTPConnection workerConnection = new FTPConnection();
        try {
            workerConnection.connect(host, port);
            if (useTls) {
                workerConnection.upgradeToTLS();
            }
            FTPResponse uResp = workerConnection.sendCommand(FTPCommand.USER, username);
            if (uResp.getCode() != 331 && !uResp.isSuccess()) {
                task.setErrorMessage(FTPErrorExplainer.explainLoginError(uResp, username));
                task.setStatus(TransferStatus.FAILED);
                return;
            }
            FTPResponse pResp = workerConnection.sendCommand(FTPCommand.PASS, password);
            if (!pResp.isSuccess()) {
                task.setErrorMessage(FTPErrorExplainer.explainLoginError(pResp, username));
                task.setStatus(TransferStatus.FAILED);
                return;
            }

            String targetDir = task.getRemoteParentDir();
            if (targetDir != null && !targetDir.isEmpty() && !"/".equals(targetDir)) {
                workerConnection.sendCommand(FTPCommand.CWD, targetDir);
            }

            runTransfer(workerConnection, task);
        } catch (Exception e) {
            if (task.getStatus() != TransferStatus.PAUSED && task.getStatus() != TransferStatus.CANCELLED) {
                task.setErrorMessage(FTPErrorExplainer.explainException(host, port, e));
                task.setStatus(TransferStatus.FAILED);
            }
        } finally {
            workerConnection.disconnect();
        }
    }

    private void executeOnSharedConnection(TransferTask task) {
        if (!sharedConnection.isConnected()) {
            task.setErrorMessage("Chưa kết nối tới máy chủ FTP.");
            task.setStatus(TransferStatus.FAILED);
            return;
        }

        synchronized (sharedConnection) {
            String previousDir = "/";
            try {
                FTPResponse pwdRes = sharedConnection.sendCommand(FTPCommand.PWD, null);
                if (pwdRes.isSuccess() && pwdRes.getMessage() != null) {
                    String msg = pwdRes.getMessage();
                    int q1 = msg.indexOf('"');
                    int q2 = msg.lastIndexOf('"');
                    if (q1 != -1 && q2 > q1) {
                        previousDir = msg.substring(q1 + 1, q2);
                    }
                }

                String targetDir = task.getRemoteParentDir();
                if (targetDir != null && !targetDir.isEmpty() && !targetDir.equals(previousDir)) {
                    sharedConnection.sendCommand(FTPCommand.CWD, targetDir);
                }

                runTransfer(sharedConnection, task);
            } catch (Exception e) {
                if (task.getStatus() != TransferStatus.PAUSED && task.getStatus() != TransferStatus.CANCELLED) {
                    task.setErrorMessage(FTPErrorExplainer.explainException(host, port, e));
                    task.setStatus(TransferStatus.FAILED);
                }
            } finally {
                try {
                    if (sharedConnection.isConnected() && previousDir != null) {
                        sharedConnection.sendCommand(FTPCommand.CWD, previousDir);
                    }
                } catch (Exception ignored) {}
            }
        }
    }

    private void runTransfer(FTPConnection conn, TransferTask task) throws Exception {
        FileTransferService transferService = new FileTransferService(conn);
        transferService.setActiveMode(activeMode);

        if (task.isAutoResumeOnStart()) {
            task.setAutoResumeOnStart(false);
            if (task.getType() == TransferTask.Type.DOWNLOAD) {
                long localLen = task.getLocalFile().exists() ? task.getLocalFile().length() : 0;
                task.setResumeOffset(localLen);
            } else {
                long remoteLen = transferService.getRemoteFileSize(task.getRemoteFileName());
                if (remoteLen > 0 && remoteLen < task.getLocalFile().length()) {
                    task.setResumeOffset(remoteLen);
                } else {
                    task.setResumeOffset(0);
                }
            }
        }

        if (task.getType() == TransferTask.Type.UPLOAD) {
            transferService.uploadFileWithProgress(task);
        } else if (task.getType() == TransferTask.Type.DOWNLOAD) {
            transferService.downloadFileWithProgress(task);
        }
    }

    public void cancelTask(TransferTask task) {
        task.setStatus(TransferStatus.CANCELLED);
    }

    public void cancelTaskById(String taskId) {
        TransferTask task = findTaskById(taskId);
        if (task != null) {
            task.setStatus(TransferStatus.CANCELLED);
        }
    }

    public boolean pauseOrResumeTaskById(String taskId) {
        TransferTask task = findTaskById(taskId);
        if (task == null) return false;
        TransferStatus st = task.getStatus();
        if (st == TransferStatus.IN_PROGRESS || st == TransferStatus.WAITING) {
            task.setStatus(TransferStatus.PAUSED);
            return true;
        } else if (st == TransferStatus.PAUSED) {
            task.setAutoResumeOnStart(true);
            task.resetForRetry(task.getTransferredBytes());
            threadPool.submit(() -> executeTask(task));
            return true;
        }
        return false;
    }

    public boolean retryTaskById(String taskId) {
        TransferTask task = findTaskById(taskId);
        if (task == null) return false;
        TransferStatus st = task.getStatus();
        if (st == TransferStatus.FAILED || st == TransferStatus.CANCELLED || st == TransferStatus.PAUSED) {
            task.setAutoResumeOnStart(st == TransferStatus.PAUSED);
            task.resetForRetry(st == TransferStatus.PAUSED ? task.getTransferredBytes() : 0);
            threadPool.submit(() -> executeTask(task));
            return true;
        }
        return false;
    }

    private TransferTask findTaskById(String taskId) {
        if (taskId == null) return null;
        synchronized (taskList) {
            for (TransferTask task : taskList) {
                if (taskId.equals(task.getId())) {
                    return task;
                }
            }
        }
        return null;
    }

    public List<TransferTask> getTaskList() {
        return taskList;
    }

    public void shutdown() {
        threadPool.shutdownNow();
    }
}
