package com.example.quickdeploy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "quick-deploy")
public class GitProperties extends WorkspaceProperties {
    private long gitCommandTimeoutSeconds = 600;
    private int sshConnectTimeoutMs = 10000;
    private boolean gitInboxScanEnabled = true;

    public long getGitCommandTimeoutSeconds() {
        return gitCommandTimeoutSeconds;
    }

    public void setGitCommandTimeoutSeconds(long value) {
        gitCommandTimeoutSeconds = value;
    }

    public int getSshConnectTimeoutMs() {
        return sshConnectTimeoutMs;
    }

    public void setSshConnectTimeoutMs(int value) {
        sshConnectTimeoutMs = value;
    }

    public boolean isGitInboxScanEnabled() {
        return gitInboxScanEnabled;
    }

    public void setGitInboxScanEnabled(boolean value) {
        gitInboxScanEnabled = value;
    }
}
