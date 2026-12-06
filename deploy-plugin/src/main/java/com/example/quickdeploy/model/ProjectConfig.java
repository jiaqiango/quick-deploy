package com.example.quickdeploy.model;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

public class ProjectConfig {

    private String projectId;
    private String name;
    private BuildTool buildTool = BuildTool.MAVEN;
    private String buildArgs = "clean package -DskipTests";
    private boolean offlineBuild = false;
    private String mavenSettingsPath;
    private String jdkHome;
    private String subModulePath;
    private String artifactRelPath;
    private String jvmOpts = "-Xms256m -Xmx512m";
    private String appArgs = "";
    private String healthCheckUrl;
    private DeploymentMode deploymentMode = DeploymentMode.RESTART;
    private String readinessPath;
    private boolean consoleSelfUpdate;
    public boolean isConsoleSelfUpdate() { return consoleSelfUpdate; }
    public void setConsoleSelfUpdate(boolean value) { consoleSelfUpdate = value; }

    public DeploymentMode getDeploymentMode() { return deploymentMode == null ? DeploymentMode.RESTART : deploymentMode; }
    public void setDeploymentMode(DeploymentMode deploymentMode) { this.deploymentMode = deploymentMode; }
    public String getReadinessPath() { return readinessPath; }
    public void setReadinessPath(String readinessPath) { this.readinessPath = readinessPath; }

    /**
     * 远程目标部署服务器列表（通过 SFTP 上传产物 + SSH 远程执行启停）
     */
    private List<RemoteServerConfig> remoteServers = new ArrayList<>();

    private String latestSourceVersion;
    private String latestBuildId;
    private String currentDeployedBuildId;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getProjectId() {
        return projectId;
    }

    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public BuildTool getBuildTool() {
        return buildTool;
    }

    public void setBuildTool(BuildTool buildTool) {
        this.buildTool = buildTool;
    }

    public String getBuildArgs() {
        return buildArgs;
    }

    public void setBuildArgs(String buildArgs) {
        this.buildArgs = buildArgs;
    }

    public boolean isOfflineBuild() {
        return offlineBuild;
    }

    public void setOfflineBuild(boolean offlineBuild) {
        this.offlineBuild = offlineBuild;
    }

    public String getMavenSettingsPath() {
        return mavenSettingsPath;
    }

    public void setMavenSettingsPath(String mavenSettingsPath) {
        this.mavenSettingsPath = mavenSettingsPath;
    }

    public String getJdkHome() {
        return jdkHome;
    }

    public void setJdkHome(String jdkHome) {
        this.jdkHome = jdkHome;
    }

    public String getSubModulePath() {
        return subModulePath;
    }

    public void setSubModulePath(String subModulePath) {
        this.subModulePath = subModulePath;
    }

    public String getArtifactRelPath() {
        return artifactRelPath;
    }

    public void setArtifactRelPath(String artifactRelPath) {
        this.artifactRelPath = artifactRelPath;
    }

    public String getJvmOpts() {
        return jvmOpts;
    }

    public void setJvmOpts(String jvmOpts) {
        this.jvmOpts = jvmOpts;
    }

    public String getAppArgs() {
        return appArgs;
    }

    public void setAppArgs(String appArgs) {
        this.appArgs = appArgs;
    }

    public String getHealthCheckUrl() {
        return healthCheckUrl;
    }

    public void setHealthCheckUrl(String healthCheckUrl) {
        this.healthCheckUrl = healthCheckUrl;
    }

    public List<RemoteServerConfig> getRemoteServers() {
        return remoteServers;
    }

    public void setRemoteServers(List<RemoteServerConfig> remoteServers) {
        this.remoteServers = remoteServers;
    }

    public String getLatestSourceVersion() {
        return latestSourceVersion;
    }

    public void setLatestSourceVersion(String latestSourceVersion) {
        this.latestSourceVersion = latestSourceVersion;
    }

    public String getLatestBuildId() {
        return latestBuildId;
    }

    public void setLatestBuildId(String latestBuildId) {
        this.latestBuildId = latestBuildId;
    }

    public String getCurrentDeployedBuildId() {
        return currentDeployedBuildId;
    }

    public void setCurrentDeployedBuildId(String currentDeployedBuildId) {
        this.currentDeployedBuildId = currentDeployedBuildId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
