package com.example.quickdeploy.service;

import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.*;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the same detached daemon/CLI protocol used by SSH, using the LOCAL transport. */
class RemotePluginIntegrationTest {
    @TempDir Path temporary;
    private Path pluginHome;

    @AfterEach
    void shutdownDaemon() throws Exception {
        if (pluginHome == null || !Files.isRegularFile(pluginHome.resolve("daemon.json"))) return;
        long pid = new ObjectMapper().readTree(pluginHome.resolve("daemon.json").toFile()).path("pid").asLong();
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroy);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) Thread.sleep(20);
        ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
    }

    @Test
    void installsPublishesRollsBackAndQueriesDurableRecordsThroughLocalTransport() throws Exception {
        Path pluginJar = Path.of("../remote-plugin/target/quick-deploy-remote-plugin.jar").toAbsolutePath();
        Assumptions.assumeTrue(Files.isRegularFile(pluginJar), "Build remote-plugin before the console integration suite");
        pluginHome = temporary.resolve("plugin");
        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(temporary.resolve("workspace").toString());
        properties.setRemotePluginHome(pluginHome.toString());
        properties.setRemotePluginJar(pluginJar.toString());
        properties.setPluginStartupTimeoutSeconds(10);
        properties.setPluginObservationSeconds(0);
        properties.setPluginDrainTimeoutSeconds(2);
        properties.setStopTimeoutSeconds(2);
        var repository = new WorkspaceRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        var service = new DeployService(repository, properties);
        RemoteServerConfig node = new RemoteServerConfig();
        node.setNodeType(DeployNodeType.LOCAL);
        node.setServerId("local");
        node.setRemoteDeployDir(temporary.resolve("site").toString());
        node.setPluginJavaBin(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        try (ServerSocket port = new ServerSocket(0)) { node.setEntryPort(port.getLocalPort()); }
        ProjectRequest project = new ProjectRequest();
        project.setProjectId("plugin-site");
        project.setName("Plugin integration site");
        project.setBuildTool(BuildTool.STATIC);
        project.setDeploymentMode(DeploymentMode.REMOTE_PLUGIN);
        project.setRemoteServers(List.of(node));
        new ProjectService(repository).saveOrUpdateProject(project);
        assertEquals(true, service.installPlugin("plugin-site", null).get(0).get("running"));
        assertEquals(true, service.pluginStatus("plugin-site", null).get(0).get("installed"));
        saveBuild(repository, "b1", zip("old.zip", Map.of("index.html", "old", "assets/old-12345678.js", "old-asset")));
        saveBuild(repository, "b2", zip("new.zip", Map.of("index.html", "new", "assets/new-12345678.js", "new-asset")));
        assertEquals("b1", service.deploy("plugin-site", deploy("b1")).deployedBuildId());
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI entry = URI.create("http://127.0.0.1:" + node.getEntryPort());
        AtomicBoolean sampling = new AtomicBoolean(true);
        List<String> failures = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> requests = CompletableFuture.runAsync(() -> {
            while (sampling.get()) {
                try {
                    var response = get(http, entry.resolve("/"));
                    if (response.statusCode() != 200 || !List.of("old", "new").contains(response.body())) failures.add(response.toString());
                    Thread.sleep(5);
                } catch (Exception e) { failures.add(e.toString()); }
            }
        });
        try {
            assertEquals("b2", service.deploy("plugin-site", deploy("b2")).deployedBuildId());
            assertEquals("new", get(http, entry.resolve("/")).body());
            assertEquals("old-asset", get(http, entry.resolve("/assets/old-12345678.js")).body());
            assertEquals("b1", service.deploy("plugin-site", deploy("b1")).deployedBuildId());
            assertEquals("old", get(http, entry.resolve("/")).body());
            var records = service.listDeployments("plugin-site");
            assertEquals(3, records.size());
            assertTrue(records.stream().allMatch(record -> record.terminal && record.success));
            assertTrue(service.getDeployment("plugin-site", records.get(0).deploymentId).success);
            assertEquals("b1", repository.getProjectOrThrow("plugin-site").getCurrentDeployedBuildId());
            assertEquals(AppStatus.RUNNING, service.getStatus("plugin-site").overallStatus());
        } finally {
            sampling.set(false);
            requests.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertTrue(failures.isEmpty(), failures.toString());
        // A definitive daemon rejection is terminal, rather than an endlessly "unknown" task.
        try (ServerSocket changedPort = new ServerSocket(0)) {
            int configuredPort = changedPort.getLocalPort();
            repository.updateProject("plugin-site", config -> config.getRemoteServers().get(0).setEntryPort(configuredPort));
        }
        assertThrows(com.example.quickdeploy.common.BusinessException.class,
                () -> service.deploy("plugin-site", deploy("b2")));
        assertTrue(service.listDeployments("plugin-site").stream()
                .anyMatch(record -> record.terminal && !record.success && "FAILED".equals(record.phase)));
        assertEquals("old", get(http, entry.resolve("/")).body());
        assertEquals(AppStatus.STOPPED, service.stop("plugin-site", null).overallStatus());
    }

    private DeployRequest deploy(String buildId) {
        DeployRequest request = new DeployRequest();
        request.setBuildId(buildId);
        return request;
    }

    private void saveBuild(WorkspaceRepository repository, String buildId, Path artifact) {
        BuildRecord record = new BuildRecord();
        record.setProjectId("plugin-site");
        record.setBuildId(buildId);
        record.setStatus(BuildStatus.SUCCESS);
        record.setArtifactPath(artifact.toString());
        record.setArtifactFileName(artifact.getFileName().toString());
        repository.saveBuildRecord(record);
    }

    private HttpResponse<String> get(HttpClient http, URI uri) throws Exception {
        return http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private Path zip(String name, Map<String, String> entries) throws Exception {
        Path path = temporary.resolve(name);
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return path;
    }
}
