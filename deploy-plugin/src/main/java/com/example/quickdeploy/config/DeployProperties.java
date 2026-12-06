package com.example.quickdeploy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "quick-deploy")
public class DeployProperties extends WorkspaceProperties {

    private String defaultMavenBin = "mvn";
    private String defaultMavenSettings = "";
    private String defaultGradleBin = "gradle";
    private long buildTimeoutSeconds = 600;
    private long stopTimeoutSeconds = 15;
    private long startupVerifySeconds = 3;
    private int sshConnectTimeoutMs = 10000;
    private long sshCommandTimeoutSeconds = 120;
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
}
