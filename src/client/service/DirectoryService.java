package client.service;

import client.network.FTPConnection;
import client.network.FTPErrorExplainer;
import client.network.FTPResponse;

import java.io.IOException;

public class DirectoryService {
    private final FTPConnection connection;
    private String lastError = "";

    public DirectoryService(FTPConnection connection) {
        this.connection = connection;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean createDirectory(String dirName) throws IOException {
        FTPResponse res = connection.sendCommand("MKD", dirName);
        if (res.isSuccess()) {
            lastError = "";
            return true;
        }
        lastError = FTPErrorExplainer.explain(res);
        return false;
    }

    public boolean deleteDirectory(String dirName) throws IOException {
        FTPResponse res = connection.sendCommand("RMD", dirName);
        if (res.isSuccess()) {
            lastError = "";
            return true;
        }
        lastError = FTPErrorExplainer.explain(res);
        return false;
    }

    public boolean deleteFile(String fileName) throws IOException {
        FTPResponse res = connection.sendCommand("DELE", fileName);
        if (res.isSuccess()) {
            lastError = "";
            return true;
        }
        lastError = FTPErrorExplainer.explain(res);
        return false;
    }

    public boolean rename(String oldName, String newName) throws IOException {
        FTPResponse res1 = connection.sendCommand("RNFR", oldName);
        if (res1.getCode() == 350) {
            FTPResponse res2 = connection.sendCommand("RNTO", newName);
            if (res2.isSuccess()) {
                lastError = "";
                return true;
            }
            lastError = FTPErrorExplainer.explain(res2);
            return false;
        }
        lastError = FTPErrorExplainer.explain(res1);
        return false;
    }

    public boolean changeDirectory(String path) throws IOException {
        FTPResponse res = connection.sendCommand("CWD", path);
        if (res.isSuccess()) {
            lastError = "";
            return true;
        }
        lastError = FTPErrorExplainer.explain(res);
        return false;
    }
}
