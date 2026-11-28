package com.example.quickdeploy.model.dto;

public class DeployRequest {

    /**
     * 指定部署的构建ID（可用于一键回滚历史构建产物；留空则默认使用最近一次成功的构建）
     */
    private String buildId;

    /**
     * 指定只部署到某一台远程服务器节点（可选，留空则默认部署到该项目配置的所有远程节点）
     */
    private String serverId;

    /**
     * 临时覆盖的 JVM 参数（可选，留空则使用项目配置的 jvmOpts）
     */
    private String customJvmOpts;

    /**
     * 临时覆盖的应用启动参数（可选，留空则使用项目配置的 appArgs）
     */
    private String customAppArgs;

    public String getBuildId() {
        return buildId;
    }

    public void setBuildId(String buildId) {
        this.buildId = buildId;
    }

    public String getServerId() {
        return serverId;
    }

    public void setServerId(String serverId) {
        this.serverId = serverId;
    }

    public String getCustomJvmOpts() {
        return customJvmOpts;
    }

    public void setCustomJvmOpts(String customJvmOpts) {
        this.customJvmOpts = customJvmOpts;
    }

    public String getCustomAppArgs() {
        return customAppArgs;
    }

    public void setCustomAppArgs(String customAppArgs) {
        this.customAppArgs = customAppArgs;
    }
}
