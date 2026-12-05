package com.example.quickdeploy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "quick-deploy")
public class DeployProperties {

    private String handoverSecret = "";
    public String getHandoverSecret() { return handoverSecret; }
    public void setHandoverSecret(String value) { handoverSecret = value; }
    private String workspaceRoot = "./workspaces";
    private String apiToken = "";
    private String defaultMavenBin = "mvn";
    private String defaultMavenSettings = "";
    private String defaultGradleBin = "gradle";
    private long buildTimeoutSeconds = 600;
    private long stopTimeoutSeconds = 15;
    private long startupVerifySeconds = 3;
    private int sshConnectTimeoutMs = 10000;
    private long sshCommandTimeoutSeconds = 120;
    private String defaultGitBin = "git";
    private long gitCommandTimeoutSeconds = 600;
    private boolean gitInboxScanEnabled = true;
    private long gitInboxScanIntervalMs = 10000;
    private String remotePluginJar = "./plugins/quick-deploy-remote-plugin.jar";
    private String remotePluginHome;
    private long pluginStartupTimeoutSeconds = 120;
    private long pluginObservationSeconds = 10;
    private long pluginDrainTimeoutSeconds = 60;

    public String getRemotePluginJar() { return remotePluginJar; }
    public void setRemotePluginJar(String remotePluginJar) { this.remotePluginJar = remotePluginJar; }
    public String getRemotePluginHome() { return remotePluginHome; }
    public void setRemotePluginHome(String remotePluginHome) { this.remotePluginHome = remotePluginHome; }
    public long getPluginStartupTimeoutSeconds() { return pluginStartupTimeoutSeconds; }
    public void setPluginStartupTimeoutSeconds(long value) { this.pluginStartupTimeoutSeconds = value; }
    public long getPluginObservationSeconds() { return pluginObservationSeconds; }
    public void setPluginObservationSeconds(long value) { this.pluginObservationSeconds = value; }
    public long getPluginDrainTimeoutSeconds() { return pluginDrainTimeoutSeconds; }
    public void setPluginDrainTimeoutSeconds(long value) { this.pluginDrainTimeoutSeconds = value; }

    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot = workspaceRoot;
    }

    public String getApiToken() {
        return apiToken;
    }

    public void setApiToken(String apiToken) {
        this.apiToken = apiToken;
    }

    public String getDefaultMavenBin() {
        return defaultMavenBin;
    }

    public void setDefaultMavenBin(String defaultMavenBin) {
        this.defaultMavenBin = defaultMavenBin;
    }

    public String getDefaultMavenSettings() {
        return defaultMavenSettings;
    }

    public void setDefaultMavenSettings(String defaultMavenSettings) {
        this.defaultMavenSettings = defaultMavenSettings;
    }

    public String getDefaultGradleBin() {
        return defaultGradleBin;
    }

    public void setDefaultGradleBin(String defaultGradleBin) {
        this.defaultGradleBin = defaultGradleBin;
    }

    public long getBuildTimeoutSeconds() {
        return buildTimeoutSeconds;
    }

    public void setBuildTimeoutSeconds(long buildTimeoutSeconds) {
        this.buildTimeoutSeconds = buildTimeoutSeconds;
    }

    public long getStopTimeoutSeconds() {
        return stopTimeoutSeconds;
    }

    public void setStopTimeoutSeconds(long stopTimeoutSeconds) {
        this.stopTimeoutSeconds = stopTimeoutSeconds;
    }

    public long getStartupVerifySeconds() {
        return startupVerifySeconds;
    }

    public void setStartupVerifySeconds(long startupVerifySeconds) {
        this.startupVerifySeconds = startupVerifySeconds;
    }

    public int getSshConnectTimeoutMs() {
        return sshConnectTimeoutMs;
    }

    public void setSshConnectTimeoutMs(int sshConnectTimeoutMs) {
        this.sshConnectTimeoutMs = sshConnectTimeoutMs;
    }

    public long getSshCommandTimeoutSeconds() {
        return sshCommandTimeoutSeconds;
    }

    public void setSshCommandTimeoutSeconds(long sshCommandTimeoutSeconds) {
        this.sshCommandTimeoutSeconds = sshCommandTimeoutSeconds;
    }

    public String getDefaultGitBin() {
        return defaultGitBin;
    }

    public void setDefaultGitBin(String defaultGitBin) {
        this.defaultGitBin = defaultGitBin;
    }

    public long getGitCommandTimeoutSeconds() {
        return gitCommandTimeoutSeconds;
    }

    public void setGitCommandTimeoutSeconds(long gitCommandTimeoutSeconds) {
        this.gitCommandTimeoutSeconds = gitCommandTimeoutSeconds;
    }

    public boolean isGitInboxScanEnabled() {
        return gitInboxScanEnabled;
    }

    public void setGitInboxScanEnabled(boolean gitInboxScanEnabled) {
        this.gitInboxScanEnabled = gitInboxScanEnabled;
    }

    public long getGitInboxScanIntervalMs() {
        return gitInboxScanIntervalMs;
    }

    public void setGitInboxScanIntervalMs(long gitInboxScanIntervalMs) {
        this.gitInboxScanIntervalMs = gitInboxScanIntervalMs;
    }
}
