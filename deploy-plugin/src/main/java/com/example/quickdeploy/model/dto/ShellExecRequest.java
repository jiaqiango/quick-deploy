package com.example.quickdeploy.model.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Request payload for executing a shell command on the build host or a configured target node.
 */
public class ShellExecRequest {

    private String targetType;
    private String serverId;
    private String workingDir;

    @NotBlank(message = "command cannot be blank")
    private String command;

    private Integer timeoutSeconds;

    public String getTargetType() {
        return targetType;
    }

    public void setTargetType(String targetType) {
        this.targetType = targetType;
    }

    public String getServerId() {
        return serverId;
    }

    public void setServerId(String serverId) {
        this.serverId = serverId;
    }

    public String getWorkingDir() {
        return workingDir;
    }

    public void setWorkingDir(String workingDir) {
        this.workingDir = workingDir;
    }

    public String getCommand() {
        return command;
    }

    public void setCommand(String command) {
        this.command = command;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
