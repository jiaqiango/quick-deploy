package com.example.quickdeploy.model.dto;

public class BuildRequest {

    /**
     * 是否异步执行编译（默认 false：同步等待返回编译结果；true：立即返回 buildId，后台编译）
     */
    private boolean async = false;

    /**
     * 临时覆盖的构建参数（可选，留空则使用项目配置的 buildArgs）
     */
    private String customBuildArgs;

    /**
     * 编译成功后是否自动触发部署（默认 false）
     */
    private boolean autoDeploy = false;

    public boolean isAsync() {
        return async;
    }

    public void setAsync(boolean async) {
        this.async = async;
    }

    public String getCustomBuildArgs() {
        return customBuildArgs;
    }

    public void setCustomBuildArgs(String customBuildArgs) {
        this.customBuildArgs = customBuildArgs;
    }

    public boolean isAutoDeploy() {
        return autoDeploy;
    }

    public void setAutoDeploy(boolean autoDeploy) {
        this.autoDeploy = autoDeploy;
    }
}
