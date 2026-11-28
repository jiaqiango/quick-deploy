package com.example.quickdeploy.util;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本地节点通道：真实 bash 执行、输出分离、超时控制与产物复制。
 */
class LocalNodeClientTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void requireBash() {
        Assumptions.assumeFalse(CommandUtils.isWindows());
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
    }

    @Test
    void executesCommandKeepingStdoutSeparateFromStderrAndExitCode() {
        try (LocalNodeClient node = new LocalNodeClient()) {
            SshExecResult result = node.exec("echo out; echo err >&2; exit 3", 10);
            assertEquals(3, result.exitCode());
            assertEquals("out", result.stdout().trim());
            assertEquals("err", result.stderr().trim());
            assertTrue(result.combinedOutput().contains("err"));
            assertEquals("local", node.describe());
        }
    }

    @Test
    void returnsPromptlyWhenCommandBackgroundsALongLivedProcess() throws Exception {
        Path logFile = tempDir.resolve("app.log");
        String script = "(exec nohup sleep 20 </dev/null >>'" + logFile + "' 2>&1) </dev/null >>'"
                + logFile + "' 2>&1 & echo \"STARTED_PID=$!\"";

        long startedAt = System.nanoTime();
        String stdout;
        try (LocalNodeClient node = new LocalNodeClient()) {
            stdout = node.exec(script, 10).stdout();
        }
        long elapsedMs = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        assertTrue(stdout.contains("STARTED_PID="), stdout);
        assertTrue(elapsedMs < 5000, "Local exec blocked on background process: " + elapsedMs + "ms");

        long pid = Long.parseLong(stdout.trim().substring("STARTED_PID=".length()));
        try {
            assertTrue(ProcessHandle.of(pid).isPresent());
        } finally {
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void timesOutAndKillsHungCommand() {
        try (LocalNodeClient node = new LocalNodeClient()) {
            BusinessException error = assertThrows(BusinessException.class, () -> node.exec("sleep 30", 1));
            assertEquals(504, error.getCode());
            assertTrue(error.getMessage().contains("timed out"));
        }
    }

    @Test
    void copiesArtifactIntoTargetDirectoryAndSkipsWhenAlreadyInPlace() throws Exception {
        Path artifact = Files.writeString(tempDir.resolve("app.jar"), "jar-bytes", StandardCharsets.UTF_8);
        Path releaseDir = tempDir.resolve("deploy/releases/b1");

        try (LocalNodeClient node = new LocalNodeClient()) {
            node.upload(artifact, releaseDir.toString(), "app.jar");
            Path copied = releaseDir.resolve("app.jar");
            assertEquals("jar-bytes", Files.readString(copied, StandardCharsets.UTF_8));

            // 源与目标为同一文件时不得清空内容
            node.upload(copied, releaseDir.toString(), "app.jar");
            assertEquals("jar-bytes", Files.readString(copied, StandardCharsets.UTF_8));

            node.upload(Files.writeString(tempDir.resolve("new.jar"), "new-bytes"), releaseDir.toString(), "app.jar");
            assertEquals("new-bytes", Files.readString(copied, StandardCharsets.UTF_8));
            assertFalse(Files.exists(releaseDir.resolve("new.jar")));
        }
    }
}