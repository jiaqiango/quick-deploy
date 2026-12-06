package com.example.quickdeploy.util;

import com.example.quickdeploy.model.RuntimeLogFile;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * 部署目标节点的执行通道：远程节点走 SSH/SFTP，本地节点走本机 bash 与文件复制。
 * DeployService 的启停/状态脚本与通道无关，两种节点共用同一套脚本与目录结构。
 */
public interface NodeClient extends AutoCloseable {

    /**
     * 在目标节点执行 Shell 命令（命令自身已由调用方包装为 bash -lc）
     */
    SshExecResult exec(String command, long timeoutSeconds);

    /**
     * 将本机编译产物投放到目标节点的 {targetDir}/{fileName}
     */
    void upload(Path localFile, String targetDir, String fileName);

    List<RuntimeLogFile> listLogFiles(String directory, long timeoutSeconds) throws IOException;

    void downloadLogFile(String directory, String path, OutputStream output, long timeoutSeconds) throws IOException;

    /**
     * 节点描述，用于日志与错误信息（如 local 或 user@host）
     */
    String describe();

    @Override
    void close();
}
