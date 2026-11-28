package com.example.quickdeploy.model;

import jakarta.validation.constraints.NotBlank;

public class RemoteServerConfig {

    /**
     * 节点标识（如 node-1、node-2；单台服务器可默认填 default）
     */
    private String serverId = "default";

    @NotBlank(message = "SSH host cannot be blank")
    private String host;

    private int port = 22;

    @NotBlank(message = "SSH username cannot be blank")
    private String username = "root";

    private SshAuthType authType = SshAuthType.PASSWORD;

    /**
     * SSH 密码（authType = PASSWORD 时必填）
     */
    private String password;

    /**
     * 编译机上的私钥文件路径（authType = PRIVATE_KEY 时必填，例如 /root/.ssh/id_rsa）
     */
    private String privateKeyPath;

    /**
     * 私钥口令（可选）
     */
    private String privateKeyPassphrase;

    /**
     * 远程服务器上的部署根目录（例如 /opt/apps/order-service）
     */
    @NotBlank(message = "remoteDeployDir cannot be blank")
    private String remoteDeployDir;

    /**
     * 远程服务器上的 java 可执行文件路径（默认 java，也可指定绝对路径如 /usr/local/jdk17/bin/java）
     */
    private String remoteJavaBin = "java";

    /**
     * 自定义远程重启命令（可选，例如 "systemctl restart order-service" 或 "sh /opt/apps/order/restart.sh"；
     * 若留空，则由系统通过 SSH 自动管理远程 PID 优雅停机 + nohup java -jar 后台启动）
     */
    private String customRestartCommand;

    /**
     * 自定义远程停止命令（可选，留空则自动按远程 app.pid 优雅停机）
     */
    private String customStopCommand;

    public String getServerId() {
        return serverId;
    }

    public void setServerId(String serverId) {
        this.serverId = serverId;
    }

    public String getHost() {
        return host;
    }

    public void setHost(String host) {
        this.host = host;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public SshAuthType getAuthType() {
        return authType;
    }

    public void setAuthType(SshAuthType authType) {
        this.authType = authType;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getPrivateKeyPath() {
        return privateKeyPath;
    }

    public void setPrivateKeyPath(String privateKeyPath) {
        this.privateKeyPath = privateKeyPath;
    }

    public String getPrivateKeyPassphrase() {
        return privateKeyPassphrase;
    }

    public void setPrivateKeyPassphrase(String privateKeyPassphrase) {
        this.privateKeyPassphrase = privateKeyPassphrase;
    }

    public String getRemoteDeployDir() {
        return remoteDeployDir;
    }

    public void setRemoteDeployDir(String remoteDeployDir) {
        this.remoteDeployDir = remoteDeployDir;
    }

    public String getRemoteJavaBin() {
        return remoteJavaBin;
    }

    public void setRemoteJavaBin(String remoteJavaBin) {
        this.remoteJavaBin = remoteJavaBin;
    }

    public String getCustomRestartCommand() {
        return customRestartCommand;
    }

    public void setCustomRestartCommand(String customRestartCommand) {
        this.customRestartCommand = customRestartCommand;
    }

    public String getCustomStopCommand() {
        return customStopCommand;
    }

    public void setCustomStopCommand(String customStopCommand) {
        this.customStopCommand = customStopCommand;
    }
}
