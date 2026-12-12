package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.AppStatus;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.BuildStatus;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.DeployNodeType;
import com.example.quickdeploy.model.NodeRuntimeStatus;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.RuntimeLogFile;
import com.example.quickdeploy.model.RuntimeStatusInfo;
import com.example.quickdeploy.model.ShellExecResult;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.model.dto.ShellExecRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本地节点端到端部署：真实 bash 启停本机进程，目录结构与远程 SSH 节点一致。
 */
class DeployServiceLocalNodeTest {

    @TempDir
    Path tempDir;

    private WorkspaceRepository repository;
    private DeployService deployService;
    private ProjectService projectService;
    private Path deployDir;
    private Path fakeJava;
    private final List<Long> startedPids = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeFalse(CommandUtils.isWindows());
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/bash")));

        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(tempDir.resolve("workspaces").toString());
        properties.setStartupVerifySeconds(1);
        properties.setStopTimeoutSeconds(3);
        properties.setSshCommandTimeoutSeconds(20);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        repository = new WorkspaceRepository(properties, mapper);
        deployService = new DeployService(repository, properties);
        projectService = new ProjectService(repository);

        deployDir = tempDir.resolve("apps/local-app");
        // java 替身：忽略 -jar 参数并保持长驻，收到 SIGTERM 立即退出
        fakeJava = Files.writeString(tempDir.resolve("fake-java"), "#!/bin/bash\nexec sleep 30\n", StandardCharsets.UTF_8);
        assertTrue(fakeJava.toFile().setExecutable(true));
    }

    @Test
    void deploysStartsTailsLogsAndStopsOnLocalNodeWithoutAnySshCredentials() throws Exception {
        Path artifact = Files.writeString(tempDir.resolve("app.jar"), "jar-bytes");
        saveBuild("b1", artifact);
        saveProject("b1");

        RuntimeStatusInfo deployed = deployService.deploy("local-app", new DeployRequest());
        assertEquals(AppStatus.RUNNING, deployed.overallStatus());
        assertEquals("b1", deployed.deployedBuildId());
        NodeRuntimeStatus node = deployed.nodes().get(0);
        assertEquals("local-1", node.serverId());
        assertNotNull(node.pid());
        startedPids.add(node.pid());
        assertTrue(ProcessHandle.of(node.pid()).isPresent());

        // 与远程节点完全一致的目录结构
        assertEquals("jar-bytes", Files.readString(deployDir.resolve("releases/b1/app.jar")));
        assertTrue(Files.isSymbolicLink(deployDir.resolve("app.jar")));
        assertEquals("b1", Files.readString(deployDir.resolve("run/current.build")).trim());
        assertTrue(Files.exists(deployDir.resolve("run/app.pid")));

        RuntimeStatusInfo status = deployService.getStatus("local-app");
        assertEquals(AppStatus.RUNNING, status.overallStatus());
        assertEquals(node.pid(), status.nodes().get(0).pid());

        List<String> logs = deployService.tailRuntimeLogs("local-app", "local-1", 50);
        assertTrue(logs.stream().anyMatch(line -> line.contains("Deploying build [b1]")), String.join("\n", logs));

        RuntimeStatusInfo stopped = deployService.stop("local-app", null);
        assertEquals(AppStatus.STOPPED, stopped.overallStatus());
        assertNull(stopped.nodes().get(0).pid());
        assertFalse(Files.exists(deployDir.resolve("run/app.pid")));
        assertFalse(ProcessHandle.of(node.pid()).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void listsAndDownloadsIndividualFilesFromTheSelectedNodesLogDirectory() throws Exception {
        saveProject(null);
        Path otherDir = tempDir.resolve("apps/other-local-node");
        RemoteServerConfig otherNode = new RemoteServerConfig();
        otherNode.setServerId("localhost");
        otherNode.setNodeType(DeployNodeType.LOCAL);
        otherNode.setRemoteDeployDir(otherDir.toString());
        repository.updateProject("local-app", project ->
                project.setRemoteServers(List.of(project.getRemoteServers().get(0), otherNode)));

        Files.writeString(Files.createDirectories(deployDir.resolve("logs")).resolve("app.log"), "first node");
        Path logs = Files.createDirectories(otherDir.resolve("logs"));
        Files.writeString(logs.resolve("app.log"), "second node");
        byte[] rotatedBytes = {0x1f, (byte) 0x8b, 0, (byte) 0xff};
        Path nested = Files.createDirectories(logs.resolve("轮转"));
        Files.write(nested.resolve(" 应用.log.1.gz "), rotatedBytes);
        Path outside = Files.writeString(otherDir.resolve("outside.log"), "outside logs");
        Files.createSymbolicLink(logs.resolve("linked.log"), outside);

        List<RuntimeLogFile> files = deployService.listRuntimeLogFiles("local-app", "localhost");
        assertEquals(List.of("app.log", "轮转/ 应用.log.1.gz "), files.stream().map(RuntimeLogFile::path).sorted().toList());
        assertEquals(rotatedBytes.length, files.stream().filter(file -> file.path().contains("轮转")).findFirst().orElseThrow().sizeBytes());

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        deployService.downloadRuntimeLogFile("local-app", "localhost", "轮转/ 应用.log.1.gz ", output);
        assertArrayEquals(rotatedBytes, output.toByteArray());
        output.reset();
        deployService.downloadRuntimeLogFile("local-app", "localhost", "app.log", output);
        assertEquals("second node", output.toString(StandardCharsets.UTF_8));

        for (String path : List.of("linked.log", "expired.log")) {
            assertEquals(404, assertThrows(BusinessException.class,
                    () -> deployService.downloadRuntimeLogFile("local-app", "localhost", path, output)).getCode());
        }
    }

    @Test
    void usesEachNodesLaunchArgumentsWithLegacyFallbackAndTemporaryOverride() throws Exception {
        Files.writeString(fakeJava, """
                #!/bin/bash
                shift 2
                for arg in "$@"; do printf 'ARG=%s\\n' "$arg"; done
                exec sleep 30
                """);
        saveBuild("b1", Files.writeString(tempDir.resolve("app.jar"), "jar-bytes"));

        Path inheritedDir = tempDir.resolve("apps/inherited");
        Path emptyDir = tempDir.resolve("apps/empty");
        RemoteServerConfig configured = localNode("local-1", deployDir);
        configured.setAppArgs("  '--label=first worker'  ");
        RemoteServerConfig inherited = localNode("local-2", inheritedDir);
        RemoteServerConfig empty = localNode("local-3", emptyDir);
        empty.setAppArgs("");
        saveProject("b1", "--label=legacy", List.of(configured, inherited, empty));

        RuntimeStatusInfo deployed = deployService.deploy("local-app", new DeployRequest());
        deployed.nodes().stream().map(NodeRuntimeStatus::pid).filter(Objects::nonNull).forEach(startedPids::add);
        assertEquals(AppStatus.RUNNING, deployed.overallStatus());
        assertEquals(List.of("ARG=--label=first worker"), launchedArguments(deployDir));
        assertEquals(List.of("ARG=--label=legacy"), launchedArguments(inheritedDir));
        assertEquals(List.of(), launchedArguments(emptyDir));

        DeployRequest temporary = new DeployRequest();
        temporary.setServerId("local-1");
        temporary.setCustomAppArgs("--label=temporary");
        RuntimeStatusInfo redeployed = deployService.deploy("local-app", temporary);
        redeployed.nodes().stream().map(NodeRuntimeStatus::pid).filter(Objects::nonNull).forEach(startedPids::add);
        assertEquals(List.of("ARG=--label=first worker", "ARG=--label=temporary"), launchedArguments(deployDir));
        assertEquals(List.of("ARG=--label=legacy"), launchedArguments(inheritedDir));

        RuntimeStatusInfo restarted = deployService.restart("local-app", "local-1");
        restarted.nodes().stream().map(NodeRuntimeStatus::pid).filter(Objects::nonNull).forEach(startedPids::add);
        assertEquals(List.of("ARG=--label=first worker", "ARG=--label=temporary", "ARG=--label=first worker"),
                launchedArguments(deployDir));
    }

    @Test
    void passesConfiguredNodeArgumentsToCustomRestartScripts() throws Exception {
        saveBuild("b1", Files.writeString(tempDir.resolve("app.jar"), "jar-bytes"));
        RemoteServerConfig node = localNode("local-1", deployDir);
        node.setAppArgs("'--label=night worker'");
        node.setCustomRestartCommand("printf '%s' \"$APP_ARGS\" > node-args.txt");
        saveProject("b1", "--label=legacy", List.of(node));

        deployService.deploy("local-app", new DeployRequest());

        assertEquals("'--label=night worker'", Files.readString(deployDir.resolve("node-args.txt")));
    }

    @Test
    void redeployOnLocalNodeStopsPreviousProcessAndSwitchesCurrentBuild() throws Exception {
        saveBuild("b1", Files.writeString(tempDir.resolve("app-b1.jar"), "old"));
        saveBuild("b2", Files.writeString(tempDir.resolve("app-b2.jar"), "new"));
        saveProject("b1");

        Long firstPid = deployService.deploy("local-app", new DeployRequest()).nodes().get(0).pid();
        startedPids.add(firstPid);
        assertTrue(ProcessHandle.of(firstPid).map(ProcessHandle::isAlive).orElse(false));

        DeployRequest rollback = new DeployRequest();
        rollback.setBuildId("b2");
        RuntimeStatusInfo second = deployService.deploy("local-app", rollback);
        Long secondPid = second.nodes().get(0).pid();
        startedPids.add(secondPid);

        assertEquals("b2", second.deployedBuildId());
        assertEquals("b2", Files.readString(deployDir.resolve("run/current.build")).trim());
        assertEquals("new", Files.readString(deployDir.resolve("releases/b2/app-b2.jar")));
        assertFalse(ProcessHandle.of(firstPid).map(ProcessHandle::isAlive).orElse(false));
        assertTrue(ProcessHandle.of(secondPid).map(ProcessHandle::isAlive).orElse(false));

        // restart 依据节点上的 current.build 选择版本
        RuntimeStatusInfo restarted = deployService.restart("local-app", "local-1");
        startedPids.add(restarted.nodes().get(0).pid());
        assertEquals("b2", restarted.deployedBuildId());
        assertEquals(AppStatus.RUNNING, restarted.overallStatus());
    }

    @Test
    void executesShellCommandsOnBuildHostAndTargetNodesWithValidationAndTimeout() throws Exception {
        saveProject(null);
        Path srcDir = Files.createDirectories(repository.getSourceDir("local-app"));
        Files.writeString(srcDir.resolve("marker.txt"), "src-marker");
        Files.createDirectories(deployDir);
        Files.writeString(deployDir.resolve("node.txt"), "node-marker");

        // 1. BUILD_HOST 默认工作目录为项目源码目录 src，支持多行脚本与非零退出码
        ShellExecRequest buildHostReq = new ShellExecRequest();
        buildHostReq.setTargetType("BUILD_HOST");
        buildHostReq.setCommand("# comment line\npwd\ncat marker.txt\necho 'err-line' >&2\nexit 7");
        ShellExecResult buildHostRes = deployService.executeShell("local-app", buildHostReq);
        assertEquals("BUILD_HOST", buildHostRes.targetType());
        assertNull(buildHostRes.serverId());
        assertEquals(srcDir.toRealPath(), Path.of(buildHostRes.workingDir()).toRealPath());
        assertEquals(7, buildHostRes.exitCode());
        assertTrue(buildHostRes.stdout().contains("src-marker"), buildHostRes.stdout());
        assertTrue(buildHostRes.stderr().contains("err-line"), buildHostRes.stderr());
        assertFalse(buildHostRes.truncated());

        // 2. NODE 默认工作目录为 remoteDeployDir，支持显式 workingDir 覆盖
        ShellExecRequest nodeReq = new ShellExecRequest();
        nodeReq.setTargetType("NODE");
        nodeReq.setServerId("local-1");
        nodeReq.setCommand("cat node.txt");
        ShellExecResult nodeRes = deployService.executeShell("local-app", nodeReq);
        assertEquals("NODE", nodeRes.targetType());
        assertEquals("local-1", nodeRes.serverId());
        assertEquals(0, nodeRes.exitCode());
        assertTrue(nodeRes.stdout().contains("node-marker"));

        ShellExecRequest customDirReq = new ShellExecRequest();
        customDirReq.setTargetType("BUILD_HOST");
        customDirReq.setWorkingDir(deployDir.toString());
        customDirReq.setCommand("cat node.txt");
        assertEquals(0, deployService.executeShell("local-app", customDirReq).exitCode());

        // 3. 参数校验
        ShellExecRequest blankCmd = new ShellExecRequest();
        blankCmd.setCommand("   ");
        assertEquals(400, assertThrows(BusinessException.class,
                () -> deployService.executeShell("local-app", blankCmd)).getCode());

        ShellExecRequest badTimeout = new ShellExecRequest();
        badTimeout.setCommand("echo hi");
        badTimeout.setTimeoutSeconds(2);
        assertEquals(400, assertThrows(BusinessException.class,
                () -> deployService.executeShell("local-app", badTimeout)).getCode());

        ShellExecRequest badTarget = new ShellExecRequest();
        badTarget.setCommand("echo hi");
        badTarget.setTargetType("UNKNOWN");
        assertEquals(400, assertThrows(BusinessException.class,
                () -> deployService.executeShell("local-app", badTarget)).getCode());

        ShellExecRequest badWorkdir = new ShellExecRequest();
        badWorkdir.setCommand("echo hi");
        badWorkdir.setWorkingDir("/tmp\nrm -rf /");
        assertEquals(400, assertThrows(BusinessException.class,
                () -> deployService.executeShell("local-app", badWorkdir)).getCode());

        ShellExecRequest missingNode = new ShellExecRequest();
        missingNode.setTargetType("NODE");
        missingNode.setServerId("no-such-node");
        missingNode.setCommand("echo hi");
        assertEquals(404, assertThrows(BusinessException.class,
                () -> deployService.executeShell("local-app", missingNode)).getCode());

        // 4. 超时返回 504 且不残留后台进程
        ShellExecRequest timeoutReq = new ShellExecRequest();
        timeoutReq.setTargetType("BUILD_HOST");
        timeoutReq.setTimeoutSeconds(5);
        timeoutReq.setCommand("sleep 30");
        assertEquals(504, assertThrows(BusinessException.class,
                () -> deployService.executeShell("local-app", timeoutReq)).getCode());
    }

    private List<String> launchedArguments(Path nodeDir) throws Exception {
        return Files.readAllLines(nodeDir.resolve("logs/app.log")).stream().filter(line -> line.startsWith("ARG=")).toList();
    }

    private RemoteServerConfig localNode(String serverId, Path directory) {
        RemoteServerConfig node = new RemoteServerConfig();
        node.setServerId(serverId);
        node.setNodeType(DeployNodeType.LOCAL);
        node.setRemoteDeployDir(directory.toString());
        node.setRemoteJavaBin(fakeJava.toString());
        return node;
    }

    private void saveProject(String latestBuildId) {
        saveProject(latestBuildId, "", List.of(localNode("local-1", deployDir)));
    }

    private void saveProject(String latestBuildId, String appArgs, List<RemoteServerConfig> nodes) {
        ProjectRequest request = new ProjectRequest();
        request.setProjectId("local-app");
        request.setName("本地节点应用");
        request.setBuildTool(BuildTool.MAVEN);
        request.setJvmOpts("");
        request.setAppArgs(appArgs);
        request.setRemoteServers(nodes);
        projectService.saveOrUpdateProject(request);

        var project = repository.getProjectOrThrow("local-app");
        project.setLatestBuildId(latestBuildId);
        repository.saveProject(project);
    }

    private void saveBuild(String buildId, Path artifact) {
        BuildRecord record = new BuildRecord();
        record.setBuildId(buildId);
        record.setProjectId("local-app");
        record.setStatus(BuildStatus.SUCCESS);
        record.setArtifactPath(artifact.toAbsolutePath().toString());
        record.setArtifactFileName(artifact.getFileName().toString());
        record.setStartTime(LocalDateTime.now());
        repository.saveBuildRecord(record);
    }

    @AfterEach
    void killLeftoverProcesses() {
        startedPids.forEach(pid -> ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly));
    }
}
