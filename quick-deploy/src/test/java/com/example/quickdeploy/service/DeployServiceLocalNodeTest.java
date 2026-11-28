package com.example.quickdeploy.service;

import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.AppStatus;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.BuildStatus;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.DeployNodeType;
import com.example.quickdeploy.model.NodeRuntimeStatus;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.RuntimeStatusInfo;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    private void saveProject(String latestBuildId) {
        RemoteServerConfig node = new RemoteServerConfig();
        node.setServerId("local-1");
        node.setNodeType(DeployNodeType.LOCAL);
        node.setRemoteDeployDir(deployDir.toString());
        node.setRemoteJavaBin(fakeJava.toString());

        ProjectRequest request = new ProjectRequest();
        request.setProjectId("local-app");
        request.setName("本地节点应用");
        request.setBuildTool(BuildTool.MAVEN);
        request.setJvmOpts("");
        request.setAppArgs("");
        request.setRemoteServers(List.of(node));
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