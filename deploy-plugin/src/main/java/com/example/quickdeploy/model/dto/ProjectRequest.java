package com.example.quickdeploy.model.dto;

import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.DeploymentMode;
import com.example.quickdeploy.model.RemoteServerConfig;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;

import java.util.ArrayList;
import java.util.List;

public class ProjectRequest {

    @NotBlank(message = "projectId cannot be blank")
    @Pattern(regexp = "^[a-zA-Z0-9_-]{2,64}$", message = "projectId must be 2-64 characters of letters, digits, underscore or hyphen")
    private String projectId;

    @NotBlank(message = "name cannot be blank")
    private String name;

    private BuildTool buildTool = BuildTool.MAVEN;
    private String buildArgs = "clean package -DskipTests";
    private Boolean offlineBuild = false;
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

    @Valid
    @NotEmpty(message = "remoteServers cannot be empty; configure at least one target SSH/SFTP server")
    private List<RemoteServerConfig> remoteServers = new ArrayList<>();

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

    public Boolean getOfflineBuild() {
        return offlineBuild;
    }

    public void setOfflineBuild(Boolean offlineBuild) {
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
}
