package com.example.quickdeploy.util;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.SshAuthType;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public final class SshRemoteClient {

    private static final Logger log = LoggerFactory.getLogger(SshRemoteClient.class);

    private SshRemoteClient() {
    }

    public record SshExecResult(
            int exitCode,
            String stdout,
            String stderr
    ) {
        public String combinedOutput() {
            if (StringUtils.hasText(stderr)) {
                return (stdout + "\n" + stderr).trim();
            }
            return stdout != null ? stdout.trim() : "";
        }
    }

    /**
     * 建立到目标服务器的 SSH Session（支持密码与私钥两种认证方式）
     */
    public static Session openSession(RemoteServerConfig server, int connectTimeoutMs) {
        try {
            JSch jsch = new JSch();
            if (server.getAuthType() == SshAuthType.PRIVATE_KEY) {
                Path keyPath = Path.of(server.getPrivateKeyPath());
                if (!Files.exists(keyPath)) {
                    throw new BusinessException(400,
                            "SSH private key file not found on build server: " + keyPath);
                }
                if (StringUtils.hasText(server.getPrivateKeyPassphrase())) {
                    jsch.addIdentity(keyPath.toAbsolutePath().toString(), server.getPrivateKeyPassphrase());
                } else {
                    jsch.addIdentity(keyPath.toAbsolutePath().toString());
                }
            }

            Session session = jsch.getSession(server.getUsername(), server.getHost(), server.getPort());
            if (server.getAuthType() == SshAuthType.PASSWORD) {
                session.setPassword(server.getPassword());
            }

            Properties config = new Properties();
            // 内网自动部署跳过首次连接的 known_hosts 交互确认
            config.put("StrictHostKeyChecking", "no");
            config.put("PreferredAuthentications", "publickey,password,keyboard-interactive");
            session.setConfig(config);

            session.connect(connectTimeoutMs);
            return session;
        } catch (JSchException e) {
            throw new BusinessException(502, String.format(
                    "Failed to connect to remote SSH server [%s@%s:%d]: %s",
                    server.getUsername(), server.getHost(), server.getPort(), e.getMessage()), e);
        }
    }

    /**
     * 通过 SFTP 递归创建远程目录并上传本地编译产物文件
     */
    public static void uploadFileViaSftp(Session session,
                                         Path localFile,
                                         String remoteDir,
                                         String remoteFileName,
                                         int connectTimeoutMs) {
        ChannelSftp sftp = null;
        try {
            sftp = (ChannelSftp) session.openChannel("sftp");
            sftp.connect(connectTimeoutMs);

            String normalizedDir = normalizeRemotePath(remoteDir);
            mkdirsRemote(sftp, normalizedDir);

            String remoteFullPath = normalizedDir + "/" + remoteFileName;
            log.info("Uploading local artifact [{}] to remote SFTP [{}:{}]",
                    localFile, session.getHost(), remoteFullPath);

            try (InputStream is = Files.newInputStream(localFile)) {
                sftp.put(is, remoteFullPath, ChannelSftp.OVERWRITE);
            }
        } catch (JSchException | SftpException | IOException e) {
            throw new BusinessException(502, String.format(
                    "SFTP upload to [%s:%s/%s] failed: %s",
                    session.getHost(), remoteDir, remoteFileName, e.getMessage()), e);
        } finally {
            if (sftp != null && sftp.isConnected()) {
                sftp.disconnect();
            }
        }
    }

    /**
     * 通过 SSH 执行远程 Shell 命令并获取退出码与输出
     */
    public static SshExecResult execCommand(Session session, String command, long timeoutSeconds) {
        ChannelExec channel = null;
        try {
            channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(command);

            ByteArrayOutputStream stdoutBuffer = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrBuffer = new ByteArrayOutputStream();
            channel.setInputStream(null);
            channel.setOutputStream(stdoutBuffer);
            channel.setErrStream(stderrBuffer);

            channel.connect();

            long deadline = System.currentTimeMillis() + Math.max(5, timeoutSeconds) * 1000L;
            while (!channel.isClosed()) {
                if (System.currentTimeMillis() > deadline) {
                    channel.disconnect();
                    throw new BusinessException(504,
                            "Remote SSH command timed out after " + timeoutSeconds + "s on host " + session.getHost());
                }
                Thread.sleep(100);
            }

            int exitCode = channel.getExitStatus();
            String stdout = stdoutBuffer.toString(StandardCharsets.UTF_8);
            String stderr = stderrBuffer.toString(StandardCharsets.UTF_8);
            return new SshExecResult(exitCode, stdout, stderr);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException("Remote SSH command interrupted", e);
        } catch (JSchException e) {
            throw new BusinessException(502,
                    "Failed to execute remote SSH command on " + session.getHost() + ": " + e.getMessage(), e);
        } finally {
            if (channel != null && channel.isConnected()) {
                channel.disconnect();
            }
        }
    }

    /**
     * 递归创建远程 SFTP 目录
     */
    public static void mkdirsRemote(ChannelSftp sftp, String remoteDir) throws SftpException {
        String normalized = normalizeRemotePath(remoteDir);
        String[] folders = normalized.split("/");
        StringBuilder currentPath = new StringBuilder();
        if (normalized.startsWith("/")) {
            currentPath.append("/");
        }

        for (String folder : folders) {
            if (folder.isEmpty()) {
                continue;
            }
            if (currentPath.length() > 1 && currentPath.charAt(currentPath.length() - 1) != '/') {
                currentPath.append("/");
            }
            currentPath.append(folder);
            String pathStr = currentPath.toString();
            try {
                sftp.stat(pathStr);
            } catch (SftpException e) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                    sftp.mkdir(pathStr);
                } else {
                    throw e;
                }
            }
        }
    }

    public static String normalizeRemotePath(String remotePath) {
        if (!StringUtils.hasText(remotePath)) {
            throw new BusinessException(400, "remotePath cannot be empty");
        }
        String p = remotePath.trim().replace('\\', '/');
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }
}
