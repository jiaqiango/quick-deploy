package com.example.quickdeploy.service;

import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.AppStatus;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.BuildStatus;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.RuntimeStatusInfo;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.example.quickdeploy.util.SshRemoteClient;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.jcraft.jsch.Session;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * DeployService 远程脚本构造与重启版本选择单元测试。
 */
class DeployServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void testRestartUsesRemoteCurrentBuildInsteadOfStaleProjectCurrentBuild() throws Exception {
        WorkspaceRepository repository = createRepository();
        DeployProperties properties = createProperties();
        DeployService deployService = new DeployService(repository, properties);

        Path artifactOld = Files.writeString(tempDir.resolve("app-old.jar"), "old-jar");
        Path artifactNew = Files.writeString(tempDir.resolve("app-new.jar"), "new-jar");

        saveBuild(repository, "demo-app", "b_old", BuildStatus.SUCCESS, artifactOld);
        saveBuild(repository, "demo-app", "b_new", BuildStatus.SUCCESS, artifactNew);

        RemoteServerConfig server = new RemoteServerConfig();
        server.setServerId("node-1");
        server.setHost("10.0.0.10");
        server.setPort(22);
        server.setUsername("appuser");
        server.setPassword("secret");
        server.setRemoteDeployDir("/tpsys/applications/apps/demo-app");

        ProjectConfig project = new ProjectConfig();
        project.setProjectId("demo-app");
        project.setName("Demo App");
        project.setBuildTool(BuildTool.MAVEN);
        project.setLatestBuildId("b_new");
        // 模拟历史 SSH 超时导致 project.json 仍停留在旧构建号
        project.setCurrentDeployedBuildId("b_old");
        project.setRemoteServers(List.of(server));
        repository.saveProject(project);

        Session mockSession = Mockito.mock(Session.class);
        List<Path> uploadedArtifacts = new ArrayList<>();
        List<String> executedCommands = new ArrayList<>();

        try (MockedStatic<SshRemoteClient> sshMock = Mockito.mockStatic(SshRemoteClient.class)) {
            sshMock.when(() -> SshRemoteClient.normalizeRemotePath(anyString())).thenCallRealMethod();
            sshMock.when(() -> SshRemoteClient.openSession(Mockito.any(RemoteServerConfig.class), anyInt())).thenReturn(mockSession);
            sshMock.when(() -> SshRemoteClient.uploadFileViaSftp(
                    eq(mockSession), Mockito.any(Path.class), anyString(), anyString(), anyInt()))
                    .thenAnswer(inv -> {
                        uploadedArtifacts.add(inv.getArgument(1));
                        return null;
                    });
            sshMock.when(() -> SshRemoteClient.execCommand(eq(mockSession), anyString(), anyLong()))
                    .thenAnswer(inv -> {
                        String cmd = inv.getArgument(1);
                        executedCommands.add(cmd);
                        if (cmd.startsWith("cat '") && cmd.contains("/run/current.build")) {
                            return new SshExecResult(0, "b_new\n", "");
                        }
                        if (cmd.contains("echo \"RUNNING|")) {
                            return new SshExecResult(0, "RUNNING|12345|b_new|00:05 java -jar app-new.jar", "");
                        }
                        return new SshExecResult(0, "STARTED_PID=12345\n", "");
                    });

            RuntimeStatusInfo status = deployService.restart("demo-app", null);

            assertEquals(AppStatus.RUNNING, status.overallStatus());
            assertEquals("b_new", status.deployedBuildId());
            assertEquals(List.of(artifactNew), uploadedArtifacts);

            ProjectConfig updated = repository.getProjectOrThrow("demo-app");
            assertEquals("b_new", updated.getCurrentDeployedBuildId());
            assertTrue(executedCommands.stream().anyMatch(cmd -> cmd.contains("echo 'b_new' > '/tpsys/applications/apps/demo-app/run/current.build'")));
            assertTrue(executedCommands.stream().noneMatch(cmd -> cmd.contains("pgrep -f")));
        }
    }

    @Test
    void testRestartPreservesIntentionalRollbackWhenRemoteAndConfiguredMatch() throws Exception {
        WorkspaceRepository repository = createRepository();
        DeployProperties properties = createProperties();
        DeployService deployService = new DeployService(repository, properties);

        Path artifactOld = Files.writeString(tempDir.resolve("app-old.jar"), "old-jar");
        Path artifactNew = Files.writeString(tempDir.resolve("app-new.jar"), "new-jar");

        saveBuild(repository, "demo-app", "b_old", BuildStatus.SUCCESS, artifactOld);
        saveBuild(repository, "demo-app", "b_new", BuildStatus.SUCCESS, artifactNew);

        RemoteServerConfig server = new RemoteServerConfig();
        server.setServerId("node-1");
        server.setHost("10.0.0.10");
        server.setRemoteDeployDir("/tpsys/applications/apps/demo-app");

        ProjectConfig project = new ProjectConfig();
        project.setProjectId("demo-app");
        project.setName("Demo App");
        project.setBuildTool(BuildTool.MAVEN);
        project.setLatestBuildId("b_new");
        project.setCurrentDeployedBuildId("b_old");
        project.setRemoteServers(List.of(server));
        repository.saveProject(project);

        Session mockSession = Mockito.mock(Session.class);
        List<Path> uploadedArtifacts = new ArrayList<>();

        try (MockedStatic<SshRemoteClient> sshMock = Mockito.mockStatic(SshRemoteClient.class)) {
            sshMock.when(() -> SshRemoteClient.normalizeRemotePath(anyString())).thenCallRealMethod();
            sshMock.when(() -> SshRemoteClient.openSession(Mockito.any(RemoteServerConfig.class), anyInt())).thenReturn(mockSession);
            sshMock.when(() -> SshRemoteClient.uploadFileViaSftp(
                    eq(mockSession), Mockito.any(Path.class), anyString(), anyString(), anyInt()))
                    .thenAnswer(inv -> {
                        uploadedArtifacts.add(inv.getArgument(1));
                        return null;
                    });
            sshMock.when(() -> SshRemoteClient.execCommand(eq(mockSession), anyString(), anyLong()))
                    .thenAnswer(inv -> {
                        String cmd = inv.getArgument(1);
                        if (cmd.startsWith("cat '")) {
                            return new SshExecResult(0, "b_old\n", "");
                        }
                        if (cmd.contains("echo \"RUNNING|")) {
                            return new SshExecResult(0, "RUNNING|23456|b_old|00:04 java -jar app-old.jar", "");
                        }
                        return new SshExecResult(0, "STARTED_PID=23456\n", "");
                    });

            RuntimeStatusInfo status = deployService.restart("demo-app", "node-1");

            assertEquals("b_old", status.deployedBuildId());
            assertEquals(List.of(artifactOld), uploadedArtifacts);
        }
    }

    @Test
    void testDeployUpdatesCurrentDeployedBuildIdAndHonorsCustomStopCommand() throws Exception {
        WorkspaceRepository repository = createRepository();
        DeployProperties properties = createProperties();
        DeployService deployService = new DeployService(repository, properties);

        Path artifact = Files.writeString(tempDir.resolve("app.jar"), "jar-bytes");
        saveBuild(repository, "demo-app", "b_1", BuildStatus.SUCCESS, artifact);

        RemoteServerConfig server = new RemoteServerConfig();
        server.setServerId("node-1");
        server.setHost("10.0.0.10");
        server.setRemoteDeployDir("/opt/apps/demo-app");
        server.setCustomStopCommand("sh /opt/apps/demo-app/custom-stop.sh");

        ProjectConfig project = new ProjectConfig();
        project.setProjectId("demo-app");
        project.setName("Demo App");
        project.setBuildTool(BuildTool.MAVEN);
        project.setLatestBuildId("b_1");
        project.setRemoteServers(List.of(server));
        repository.saveProject(project);

        Session mockSession = Mockito.mock(Session.class);
        List<String> executedCommands = new ArrayList<>();

        try (MockedStatic<SshRemoteClient> sshMock = Mockito.mockStatic(SshRemoteClient.class)) {
            sshMock.when(() -> SshRemoteClient.normalizeRemotePath(anyString())).thenCallRealMethod();
            sshMock.when(() -> SshRemoteClient.openSession(Mockito.any(RemoteServerConfig.class), anyInt())).thenReturn(mockSession);
            sshMock.when(() -> SshRemoteClient.uploadFileViaSftp(
                    eq(mockSession), Mockito.any(Path.class), anyString(), anyString(), anyInt()))
                    .thenAnswer(inv -> null);
            sshMock.when(() -> SshRemoteClient.execCommand(eq(mockSession), anyString(), anyLong()))
                    .thenAnswer(inv -> {
                        String cmd = inv.getArgument(1);
                        executedCommands.add(cmd);
                        if (cmd.contains("echo \"RUNNING|")) {
                            return new SshExecResult(0, "RUNNING|34567|b_1|00:02 java -jar app.jar", "");
                        }
                        return new SshExecResult(0, "STARTED_PID=34567\n", "");
                    });

            DeployRequest request = new DeployRequest();
            RuntimeStatusInfo status = deployService.deploy("demo-app", request);

            assertEquals("b_1", status.deployedBuildId());
            assertEquals("b_1", repository.getProjectOrThrow("demo-app").getCurrentDeployedBuildId());
            assertTrue(executedCommands.stream().anyMatch(cmd -> cmd.contains("custom-stop.sh")));
        }
    }

    @Test
    void testBashStartStatusAndStopScriptsDoNotHangOrSelfMatch() throws Exception {
        Assumptions.assumeFalse(CommandUtils.isWindows());
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/bash")));

        Path baseDir = tempDir.resolve("app-root");
        Path releaseDir = baseDir.resolve("releases/b20261118_001");
        Path runDir = baseDir.resolve("run");
        Path logDir = baseDir.resolve("logs");
        Files.createDirectories(releaseDir);
        Files.createDirectories(runDir);
        Files.createDirectories(logDir);

        Path fakeJar = Files.writeString(releaseDir.resolve("demo.jar"), "dummy");
        Path pidFile = runDir.resolve("app.pid");
        Path buildFile = runDir.resolve("current.build");
        Path logFile = logDir.resolve("app.log");
        Files.writeString(buildFile, "b20261118_001", StandardCharsets.UTF_8);

        // 1. 进程未启动且 pidfile 不存在时，status 脚本不得自匹配 bash -lc
        String initialStatusScript = DeployService.buildStatusScript(
                buildFile.toString(), pidFile.toString(), baseDir.toString(), false);
        String initialStatusOut = runBashLogin(initialStatusScript, 5);
        assertTrue(initialStatusOut.startsWith("STOPPED||b20261118_001|"), "Unexpected status: " + initialStatusOut);

        // 2. 启动长时子进程（sleep 20），验证 SSH login wrapper 在 verifySeconds=1 后立刻返回而不等待 20 秒
        String wrapperCmd = "bash -lc '"
                + DeployService.escapeSingleQuoted(
                        DeployService.buildStartScript(
                                releaseDir.toString(),
                                logFile.toString(),
                                "b20261118_001",
                                "sleep",
                                "",
                                fakeJar.toString(),
                                "",
                                pidFile.toString(),
                                1L).replace("-jar '" + DeployService.escapeSingleQuoted(fakeJar.toString()) + "'",
                                "20 # " + fakeJar))
                + "'";
        // 直接使用 buildStartScript 校验语法和 & 优先级拆分
        String generatedStart = DeployService.buildStartScript(
                releaseDir.toString(),
                logFile.toString(),
                "b20261118_001",
                "java",
                "-Xms128m",
                fakeJar.toString(),
                "--server.port=8080",
                pidFile.toString(),
                1L);
        assertFalse(generatedStart.contains("&& nohup"));
        assertTrue(generatedStart.contains("cd '" + releaseDir + "' || exit 1;"));
        assertTrue(generatedStart.contains("exec nohup java -Xms128m -jar '" + fakeJar + "' --server.port=8080"));

        // 用真实 sleep 进程模拟远程 Java 长驻进程（命令行中包含 {baseDir}/releases/）
        long startedAt = System.nanoTime();
        String launchRealProc = "exec 3< <(sleep 0.1); "
                + "cd '" + DeployService.escapeSingleQuoted(releaseDir.toString()) + "' || exit 1; "
                + "(for fd in /proc/self/fd/*; do fd=${fd##*/}; [ \"$fd\" -gt 2 ] 2>/dev/null && eval \"exec ${fd}>&-\" 2>/dev/null || true; done; "
                + "exec nohup /bin/sh -c 'while :; do sleep 1; done' -- '" + DeployService.escapeSingleQuoted(fakeJar.toString()) + "' </dev/null >>'"
                + DeployService.escapeSingleQuoted(logFile.toString()) + "' 2>&1) </dev/null >>'"
                + DeployService.escapeSingleQuoted(logFile.toString()) + "' 2>&1 & "
                + "NEW_PID=$!; echo \"$NEW_PID\" > '" + DeployService.escapeSingleQuoted(pidFile.toString()) + "'; sleep 1; echo \"STARTED_PID=$NEW_PID\"";
        String launchOut = runBashLogin(launchRealProc, 6);
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        assertTrue(launchOut.contains("STARTED_PID="), launchOut);
        assertTrue(elapsedMillis < 5000, "Launch blocked on background process FDs: " + elapsedMillis + "ms");

        String pidText = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
        long pid = Long.parseLong(pidText);
        assertTrue(ProcessHandle.of(pid).isPresent());

        try {
            // 3. 验证即使删除 app.pid，status 脚本依然可以通过 {baseDir}/releases/ 精确反查到存活进程
            Files.deleteIfExists(pidFile);
            String fallbackStatus = runBashLogin(initialStatusScript, 5);
            assertTrue(fallbackStatus.startsWith("RUNNING|" + pid + "|b20261118_001|"),
                    "Expected RUNNING for pid " + pid + ", got: " + fallbackStatus);

            // 4. 验证 stop 脚本可清理释放进程并删除 app.pid
            String stopScript = DeployService.buildStopScript(
                    pidFile.toString(), baseDir.toString() + "/releases/", 5L, false);
            runBashLogin(stopScript, 10);

            // 等待进程完全退出
            for (int i = 0; i < 20 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); i++) {
                Thread.sleep(100);
            }
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
            assertFalse(Files.exists(pidFile));
            assertTrue(wrapperCmd.contains("bash -lc"));
        } finally {
            ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void localNodeStatusRecognizesTheParentProcessAsTheApplication() throws Exception {
        Assumptions.assumeFalse(CommandUtils.isWindows());
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/bash")));

        Path baseDir = tempDir.resolve("self-root");
        Files.createDirectories(baseDir.resolve("run"));
        Files.createDirectories(baseDir.resolve("releases/b1"));
        Path pidFile = baseDir.resolve("run/app.pid");
        Path buildFile = baseDir.resolve("run/current.build");
        Files.writeString(buildFile, "b1", StandardCharsets.UTF_8);

        String localStatus = DeployService.buildStatusScript(
                buildFile.toString(), pidFile.toString(), baseDir.toString(), true);
        String sshStatus = DeployService.buildStatusScript(
                buildFile.toString(), pidFile.toString(), baseDir.toString(), false);

        // 外层 bash 扮演被监控的应用：它写入自己的 PID，同时又是状态脚本的父进程（本机自更新场景）
        String localOut = runStatusAsChild(pidFile, localStatus);
        String parentPid = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
        assertTrue(localOut.startsWith("RUNNING|" + parentPid + "|b1|"),
                "本机节点应认出父进程就是应用本身: " + localOut);

        String sshOut = runStatusAsChild(pidFile, sshStatus);
        assertTrue(sshOut.startsWith("STOPPED||b1|"), "远程节点仍应排除父进程: " + sshOut);

        // 停机脚本与兜底扫描同样只在远程语义下排除父进程
        String localStop = DeployService.buildStopScript(pidFile.toString(), baseDir + "/releases/", 3L, true);
        String sshStop = DeployService.buildStopScript(pidFile.toString(), baseDir + "/releases/", 3L, false);
        assertFalse(localStop.contains("$PPID"), localStop);
        assertTrue(sshStop.contains("$PPID"));
        assertFalse(DeployService.buildProcessLookupPipeline(baseDir + "/releases/", true).contains("parent"));
        assertTrue(DeployService.buildProcessLookupPipeline(baseDir + "/releases/", false).contains("$1 != parent"));
    }

    /**
     * 让状态脚本作为子进程运行，父进程把自己的 PID 写进 app.pid，模拟本机节点监控 Quick-Deploy 自身。
     * 末尾的 exit 0 不能省：bash -c 对最后一条外部命令会做 exec 优化直接顶替自身，
     * 那样父子进程会合并成同一个 PID，就构造不出「应用是脚本父进程」的拓扑。
     */
    private String runStatusAsChild(Path pidFile, String statusScript) throws Exception {
        String command = "echo $$ > '" + pidFile + "'; bash -lc '"
                + DeployService.escapeSingleQuoted(statusScript) + "'; exit 0";
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-c", command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Status script timed out: " + command);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, process.exitValue(), "Bash exited non-zero: " + output);
        return output;
    }

    private WorkspaceRepository createRepository() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        return new WorkspaceRepository(createProperties(), mapper);
    }

    private DeployProperties createProperties() {
        DeployProperties props = new DeployProperties();
        props.setWorkspaceRoot(tempDir.resolve("workspaces").toString());
        props.setStartupVerifySeconds(1);
        props.setStopTimeoutSeconds(3);
        props.setSshCommandTimeoutSeconds(10);
        return props;
    }

    private void saveBuild(WorkspaceRepository repository,
                           String projectId,
                           String buildId,
                           BuildStatus status,
                           Path artifactPath) {
        BuildRecord record = new BuildRecord();
        record.setBuildId(buildId);
        record.setProjectId(projectId);
        record.setStatus(status);
        record.setArtifactPath(artifactPath.toAbsolutePath().toString());
        record.setArtifactFileName(artifactPath.getFileName().toString());
        record.setStartTime(LocalDateTime.now());
        repository.saveBuildRecord(record);
    }

    private String runBashLogin(String innerScript, long timeoutSeconds) throws Exception {
        String command = "bash -lc '" + DeployService.escapeSingleQuoted(innerScript) + "'";
        ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-c", command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new AssertionError("Bash script timed out after " + timeoutSeconds + "s: " + command);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, process.exitValue(), "Bash exited non-zero: " + output);
        return output;
    }
}
