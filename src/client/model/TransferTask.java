package client.model;

import java.io.File;

public class TransferTask {
    public enum Type { UPLOAD, DOWNLOAD }

    private final String id;
    private final Type type;
    private final File localFile;
    private final String remotePath;

    private volatile long totalBytes;
    private volatile long transferredBytes;
    private volatile double speedBytesPerSec;
    private volatile TransferStatus status;
    private String errorMessage;
    private long resumeOffset = 0; // Offset cho lệnh REST (Resume dở dang)
    private boolean autoResumeOnStart = false;
    private String checksum;
    private String integrityStatus = "-";

    // Interface lắng nghe sự thay đổi tiến độ / trạng thái
    public interface TransferListener {
        void onProgressUpdate(TransferTask task);
        void onStatusChange(TransferTask task);
    }

    private TransferListener listener;

    public TransferTask(String id, Type type, File localFile, String remotePath) {
        this.id = id;
        this.type = type;
        this.localFile = localFile;
        this.remotePath = remotePath;
        this.totalBytes = (type == Type.UPLOAD && localFile.exists()) ? localFile.length() : 0;
        this.transferredBytes = 0;
        this.speedBytesPerSec = 0;
        this.status = TransferStatus.WAITING;
    }

    // --- Getters & Setters ---
    public String getId() { return id; }
    public Type getType() { return type; }
    public File getLocalFile() { return localFile; }
    public String getRemotePath() { return remotePath; }
    public String getRemoteFileName() {
        if (remotePath == null) return "";
        int idx = remotePath.lastIndexOf('/');
        return (idx >= 0) ? remotePath.substring(idx + 1) : remotePath;
    }
    public String getRemoteParentDir() {
        if (remotePath == null) return "/";
        int idx = remotePath.lastIndexOf('/');
        if (idx < 0) return "/";
        String parent = remotePath.substring(0, idx);
        return parent.isEmpty() ? "/" : parent;
    }
    public long getTotalBytes() { return totalBytes; }
    public void setTotalBytes(long totalBytes) { this.totalBytes = totalBytes; }
    public long getTransferredBytes() { return transferredBytes; }
    public double getSpeedBytesPerSec() { return speedBytesPerSec; }
    public TransferStatus getStatus() { return status; }

    public void setStatus(TransferStatus status) {
        this.status = status;
        if (listener != null) {
            listener.onStatusChange(this);
        }
    }

    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public long getResumeOffset() { return resumeOffset; }
    public void setResumeOffset(long resumeOffset) { this.resumeOffset = resumeOffset; }
    public boolean isAutoResumeOnStart() { return autoResumeOnStart; }
    public void setAutoResumeOnStart(boolean autoResumeOnStart) { this.autoResumeOnStart = autoResumeOnStart; }
    public void resetForRetry(long newResumeOffset) {
        this.resumeOffset = Math.max(0, newResumeOffset);
        this.transferredBytes = this.resumeOffset;
        this.speedBytesPerSec = 0;
        this.errorMessage = null;
        this.integrityStatus = "-";
        setStatus(TransferStatus.WAITING);
    }
    public String getChecksum() { return checksum; }
    public void setChecksum(String checksum) { this.checksum = checksum; }
    public String getIntegrityStatus() { return integrityStatus; }
    public void setIntegrityStatus(String integrityStatus) {
        this.integrityStatus = integrityStatus;
        if (listener != null) {
            listener.onProgressUpdate(this);
        }
    }
    public void setListener(TransferListener listener) { this.listener = listener; }

    // Tính phần trăm % hoàn thành
    public double getProgressPercentage() {
        if (totalBytes <= 0) return 0;
        return (double) transferredBytes / totalBytes * 100.0;
    }

    /**
     * Ước tính thời gian còn lại (ETA)
     */
    public String getETA() {
        if (status == TransferStatus.COMPLETED) return "00s";
        if (totalBytes <= 0 || speedBytesPerSec <= 0 || transferredBytes >= totalBytes) {
            return "-";
        }
        long remainingBytes = totalBytes - transferredBytes;
        long seconds = (long) (remainingBytes / speedBytesPerSec);
        if (seconds < 60) {
            return String.format("%02ds", seconds);
        } else if (seconds < 3600) {
            return String.format("%02dm:%02ds", seconds / 60, seconds % 60);
        } else {
            return String.format("%02dh:%02dm", seconds / 3600, (seconds % 3600) / 60);
        }
    }

    // Cập nhật số bytes đã truyền và tính tốc độ
    public void updateProgress(long transferred, double speed) {
        this.transferredBytes = transferred;
        this.speedBytesPerSec = speed;
        if (listener != null) {
            listener.onProgressUpdate(this);
        }
    }

    @Override
    public String toString() {
        return String.format("[%s] %-8s %-20s -> %-20s [%.1f%%] (%.2f KB/s) Status: %s",
                id, type, localFile.getName(), remotePath,
                getProgressPercentage(), speedBytesPerSec / 1024.0, status);
    }
}

