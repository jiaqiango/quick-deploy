package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.GitAuthConfig;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import org.eclipse.jgit.errors.TransportException;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.RemoteSession;
import org.eclipse.jgit.transport.SshSessionFactory;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.util.FS;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * 基于 JSch 的纯 Java Git SSH 会话工厂（无需本地安装 ssh/git 客户端，兼容 OpenSSH 8+/9+ 算法）。
 */
public class JschGitSshSessionFactory extends SshSessionFactory {

    private final GitAuthConfig authConfig;
    private final int connectTimeoutMs;

    /**
     * 构造 SSH 会话工厂。
     *
     * @param authConfig       Git SSH 私钥认证配置
     * @param connectTimeoutMs 默认连接超时时间（毫秒）
     */
    public JschGitSshSessionFactory(GitAuthConfig authConfig, int connectTimeoutMs) {
        this.authConfig = authConfig;
        this.connectTimeoutMs = Math.max(5000, connectTimeoutMs);
    }

    /**
     * 建立到远程 Git 仓库主机的 SSH 会话。
     *
     * @param uri                 目标仓库 URI
     * @param credentialsProvider 凭据提供器
     * @param fs                  文件系统抽象
     * @param tms                 超时时间（毫秒）
     * @return JGit 远程 SSH 会话实例
     * @throws TransportException 建立 SSH 连接失败时抛出
     */
    @Override
    public RemoteSession getSession(URIish uri, CredentialsProvider credentialsProvider, FS fs, int tms)
            throws TransportException {
        if (authConfig == null || !StringUtils.hasText(authConfig.getSshPrivateKeyPath())) {
            throw new BusinessException(400, "sshPrivateKeyPath is required when authType=SSH_KEY");
        }
        String keyPathStr = authConfig.getSshPrivateKeyPath().trim();
        Path keyPath = Path.of(keyPathStr);
        if (!Files.isRegularFile(keyPath)) {
            throw new BusinessException(400, "SSH private key file not found on server: " + keyPath);
        }

        int effectiveTimeout = tms > 0 ? tms : connectTimeoutMs;
        String user = StringUtils.hasText(uri.getUser()) ? uri.getUser() : "git";
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 22;

        try {
            JSch jsch = new JSch();
            if (StringUtils.hasText(authConfig.getSshPrivateKeyPassphrase())) {
                jsch.addIdentity(keyPath.toAbsolutePath().toString(), authConfig.getSshPrivateKeyPassphrase());
            } else {
                jsch.addIdentity(keyPath.toAbsolutePath().toString());
            }

            Session session = jsch.getSession(user, host, port);
            Properties config = new Properties();
            config.put("StrictHostKeyChecking", "no");
            config.put("PreferredAuthentications", "publickey");
            session.setConfig(config);
            session.connect(effectiveTimeout);
            return new JschRemoteSession(session, effectiveTimeout);
        } catch (JSchException e) {
            throw new TransportException(uri, "SSH connection failed: " + e.getMessage(), e);
        }
    }

    /**
     * 返回会话工厂类型标识。
     *
     * @return 工厂类型名称
     */
    @Override
    public String getType() {
        return "jsch";
    }

    private static final class JschRemoteSession implements RemoteSession {

        private final Session session;
        private final int defaultTimeoutMs;

        private JschRemoteSession(Session session, int defaultTimeoutMs) {
            this.session = session;
            this.defaultTimeoutMs = defaultTimeoutMs;
        }

        @Override
        public Process exec(String commandName, int timeout) throws IOException {
            try {
                ChannelExec channel = (ChannelExec) session.openChannel("exec");
                channel.setCommand(commandName);
                InputStream stdout = channel.getInputStream();
                InputStream stderr = channel.getErrStream();
                OutputStream stdin = channel.getOutputStream();
                int connectMs = timeout > 0 ? timeout * 1000 : defaultTimeoutMs;
                channel.connect(connectMs);
                return new JschChannelProcess(channel, stdin, stdout, stderr);
            } catch (JSchException e) {
                throw new IOException("Failed to execute SSH git command [" + commandName + "]: " + e.getMessage(), e);
            }
        }

        @Override
        public void disconnect() {
            if (session.isConnected()) {
                session.disconnect();
            }
        }
    }

    private static final class JschChannelProcess extends Process {

        private final ChannelExec channel;
        private final OutputStream stdin;
        private final InputStream stdout;
        private final InputStream stderr;

        private JschChannelProcess(ChannelExec channel, OutputStream stdin, InputStream stdout, InputStream stderr) {
            this.channel = channel;
            this.stdin = stdin;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return stderr;
        }

        @Override
        public int waitFor() throws InterruptedException {
            while (!channel.isClosed()) {
                Thread.sleep(20);
            }
            return channel.getExitStatus();
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            long deadline = System.nanoTime() + unit.toNanos(Math.max(0L, timeout));
            while (!channel.isClosed()) {
                if (System.nanoTime() >= deadline) {
                    return false;
                }
                Thread.sleep(20);
            }
            return true;
        }

        @Override
        public int exitValue() {
            if (!channel.isClosed()) {
                throw new IllegalThreadStateException("Remote SSH channel has not exited yet");
            }
            return channel.getExitStatus();
        }

        @Override
        public void destroy() {
            if (channel.isConnected()) {
                channel.disconnect();
            }
        }

        @Override
        public Process destroyForcibly() {
            destroy();
            return this;
        }

        @Override
        public boolean isAlive() {
            return !channel.isClosed();
        }
    }
}
