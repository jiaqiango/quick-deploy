package com.example.quickdeploy.util;

import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.RuntimeLogFile;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;
import com.jcraft.jsch.Session;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * 远程 SSH/SFTP 节点通道，全部委托既有 {@link SshRemoteClient}
 */
public final class SshNodeClient implements NodeClient {

    private final Session session;
    private final RemoteServerConfig server;
    private final int connectTimeoutMs;

    public SshNodeClient(Session session, RemoteServerConfig server, int connectTimeoutMs) {
        this.session = session;
        this.server = server;
        this.connectTimeoutMs = connectTimeoutMs;
    }

    @Override
    public SshExecResult exec(String command, long timeoutSeconds) {
        return SshRemoteClient.execCommand(session, command, timeoutSeconds);
    }

    @Override
    public void upload(Path localFile, String targetDir, String fileName) {
        SshRemoteClient.uploadFileViaSftp(session, localFile, targetDir, fileName, connectTimeoutMs);
    }

    @Override
    public List<RuntimeLogFile> listLogFiles(String directory, long timeoutSeconds) throws IOException {
        return NodeLogFiles.listSftp(session, directory, connectTimeoutMs, timeoutSeconds);
    }

    @Override
    public void downloadLogFile(String directory, String path, OutputStream output, long timeoutSeconds) throws IOException {
        NodeLogFiles.downloadSftp(session, directory, path, output, connectTimeoutMs, timeoutSeconds);
    }

    @Override
    public String describe() {
        return server.getUsername() + "@" + server.getHost();
    }

    @Override
    public void close() {
        if (session != null && session.isConnected()) {
            session.disconnect();
        }
    }
}
