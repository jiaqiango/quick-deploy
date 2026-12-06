package com.example.quickdeploy.model;

public class GitAuthConfig {

    private GitAuthType authType = GitAuthType.NONE;
    private String sshPrivateKeyPath;
    private String sshPrivateKeyPassphrase;
    private String httpsUsername = "git";
    private String httpsToken;

    public GitAuthType getAuthType() {
        return authType;
    }

    public void setAuthType(GitAuthType authType) {
        this.authType = authType;
    }

    public String getSshPrivateKeyPath() {
        return sshPrivateKeyPath;
    }

    public void setSshPrivateKeyPath(String sshPrivateKeyPath) {
        this.sshPrivateKeyPath = sshPrivateKeyPath;
    }

    public String getSshPrivateKeyPassphrase() {
        return sshPrivateKeyPassphrase;
    }

    public void setSshPrivateKeyPassphrase(String sshPrivateKeyPassphrase) {
        this.sshPrivateKeyPassphrase = sshPrivateKeyPassphrase;
    }

    public String getHttpsUsername() {
        return httpsUsername;
    }

    public void setHttpsUsername(String httpsUsername) {
        this.httpsUsername = httpsUsername;
    }

    public String getHttpsToken() {
        return httpsToken;
    }

    public void setHttpsToken(String httpsToken) {
        this.httpsToken = httpsToken;
    }
}
