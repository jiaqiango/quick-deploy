package com.example.quickdeploy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the file transfer plugin.
 */
@ConfigurationProperties(prefix = "quick-deploy")
public class FileTransferProperties extends WorkspaceProperties {
    public static final long HARD_MAX_BYTES = 500L * 1024 * 1024;

    private String fileTransferRoot = "";
    private long fileTransferMaxBytes = HARD_MAX_BYTES;
    private int fileTransferMaxEntries = 5000;

    public String getFileTransferRoot() {
        return fileTransferRoot;
    }

    public void setFileTransferRoot(String fileTransferRoot) {
        this.fileTransferRoot = fileTransferRoot;
    }

    public long getFileTransferMaxBytes() {
        return fileTransferMaxBytes;
    }

    public void setFileTransferMaxBytes(long fileTransferMaxBytes) {
        this.fileTransferMaxBytes = fileTransferMaxBytes;
    }

    public int getFileTransferMaxEntries() {
        return fileTransferMaxEntries;
    }

    public void setFileTransferMaxEntries(int fileTransferMaxEntries) {
        this.fileTransferMaxEntries = fileTransferMaxEntries;
    }
}
