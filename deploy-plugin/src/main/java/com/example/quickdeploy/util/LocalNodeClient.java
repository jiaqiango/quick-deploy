package com.example.quickdeploy.util;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.RuntimeLogFile;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 本地节点通道：在 Quick-Deploy 所在本机用 bash 执行同一套部署脚本，产物直接复制而非 SFTP。
 * 依赖 bash（Linux / macOS / WSL），Windows 上的 JVM 不支持本地节点。
 */
public final class LocalNodeClient implements NodeClient {

    private static final Logger log = LoggerFactory.getLogger(LocalNodeClient.class);
    private static final long IO_DRAIN_SECONDS = 5;

    public LocalNodeClient() {
        if (CommandUtils.isWindows()) {
            throw new BusinessException(400,
                    "本地节点部署依赖 bash，仅支持 Linux / macOS / WSL；Windows 上的服务请改用 SSH 远程节点");
        }
    }

    @Override
    public SshExecResult exec(String command, long timeoutSeconds) {
        long timeout = Math.max(5, timeoutSeconds);
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("bash", "-c", command);
            process = builder.start();
            // 与 SSH exec 一致：不提供 stdin，避免脚本等待输入
            process.getOutputStream().close();

            CompletableFuture<String> stdout = readAsync(process.getInputStream());
            CompletableFuture<String> stderr = readAsync(process.getErrorStream());

            if (!process.waitFor(timeout, TimeUnit.SECONDS)) {
                process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor(IO_DRAIN_SECONDS, TimeUnit.SECONDS);
                throw new BusinessException(504,
                        "Local command timed out after " + timeoutSeconds + "s on local node");
            }
            return new SshExecResult(process.exitValue(),
                    await(stdout), await(stderr));
        } catch (IOException e) {
            throw new BusinessException(500, "Failed to execute local command on local node: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException("Local command interrupted", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Override
    public void upload(Path localFile, String targetDir, String fileName) {
        Path dir = Path.of(SshRemoteClient.normalizeRemotePath(targetDir));
        Path target = dir.resolve(fileName);
        try {
            Files.createDirectories(dir);
            if (Files.exists(target) && Files.isSameFile(localFile, target)) {
                log.info("Local artifact [{}] already in place, skip copy", target);
                return;
            }
            log.info("Copying local artifact [{}] to local node [{}]", localFile, target);
            Files.copy(localFile, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new BusinessException(500, String.format(
                    "Local artifact copy to [%s] failed: %s", target, e.getMessage()), e);
        }
    }

    @Override
    public List<RuntimeLogFile> listLogFiles(String directory, long timeoutSeconds) throws IOException {
        return NodeLogFiles.listLocal(Path.of(directory));
    }

    @Override
    public void downloadLogFile(String directory, String path, OutputStream output, long timeoutSeconds) throws IOException {
        NodeLogFiles.downloadLocal(Path.of(directory), path, output);
    }

    @Override
    public String describe() {
        return "local";
    }

    @Override
    public void close() {
        // 本机执行无常驻连接
    }

    /**
     * 后台读取输出流：stdout / stderr 分开收集，且读取不会阻塞超时控制
     */
    private static CompletableFuture<String> readAsync(InputStream stream) {
        CompletableFuture<String> future = new CompletableFuture<>();
        Thread reader = new Thread(() -> {
            try (InputStream in = stream) {
                future.complete(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (Throwable e) {
                future.completeExceptionally(e);
            }
        }, "qd-local-node-io");
        reader.setDaemon(true);
        reader.start();
        return future;
    }

    private static String await(CompletableFuture<String> future) throws InterruptedException {
        try {
            return future.get(IO_DRAIN_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new BusinessException(504, "Local command output could not be drained on local node");
        } catch (ExecutionException e) {
            throw new BusinessException(500, "Failed to read local command output: " + e.getCause().getMessage(), e);
        }
    }
}
