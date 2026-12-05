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

import javax.tools.ToolProvider;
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
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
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
        Path pluginJar = Path.of("remote-plugin/target/quick-deploy-remote-plugin.jar").toAbsolutePath();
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

    @Test
    void consoleSelfUpdateEndToEndThroughDetachedPluginDaemon() throws Exception {
        Path pluginJar = Path.of("remote-plugin/target/quick-deploy-remote-plugin.jar").toAbsolutePath();
        Assumptions.assumeTrue(Files.isRegularFile(pluginJar), "Build remote-plugin before the console integration suite");
        pluginHome = temporary.resolve("console-plugin");
        Path deployDir = temporary.resolve("console-app");
        int entryPort;
        try (ServerSocket socket = new ServerSocket(0)) { entryPort = socket.getLocalPort(); }

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path v1Jar = compileConsoleFixtureJar("console-v1.jar", "v1");
        Path v2Jar = compileConsoleFixtureJar("console-v2.jar", "v2");

        // Start daemon and bootstrap initial console via PluginMain CLI.
        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(temporary.resolve("console-ws").toString());
        properties.setRemotePluginHome(pluginHome.toString());
        properties.setRemotePluginJar(pluginJar.toString());
        properties.setApiToken("console-token");
        properties.setPluginStartupTimeoutSeconds(15);
        properties.setPluginObservationSeconds(1);
        properties.setPluginDrainTimeoutSeconds(2);
        properties.setStopTimeoutSeconds(2);
        var repository = new WorkspaceRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        var service = new DeployService(repository, properties);

        RemoteServerConfig node = new RemoteServerConfig();
        node.setNodeType(DeployNodeType.LOCAL);
        node.setServerId("self");
        node.setRemoteDeployDir(deployDir.toString());
        node.setRemoteJavaBin(javaBin);
        node.setPluginJavaBin(javaBin);
        node.setEntryPort(entryPort);

        ProjectRequest project = new ProjectRequest();
        project.setProjectId("quick-deploy");
        project.setName("Console Self Update");
        project.setBuildTool(BuildTool.MAVEN);
        project.setDeploymentMode(DeploymentMode.REMOTE_PLUGIN);
        project.setConsoleSelfUpdate(true);
        project.setReadinessPath("/internal/self-update/ready");
        project.setJvmOpts("-Xmx64m");
        project.setAppArgs("--spring.profiles.active=prod");
        project.setRemoteServers(List.of(node));
        ProjectConfig saved = new ProjectService(repository).saveOrUpdateProject(project);

        assertEquals(true, service.installPlugin("quick-deploy", null).get(0).get("running"));
        Path configJson = temporary.resolve("console-project.json");
        new ObjectMapper().registerModule(new JavaTimeModule()).writeValue(configJson.toFile(), saved);

        Process bootstrap = new ProcessBuilder(javaBin, "-jar", pluginJar.toString(),
                "bootstrap-console", "--home", pluginHome.toString(),
                "--request", configJson.toString(), "--jar", v1Jar.toString())
                .redirectErrorStream(true).start();
        String bootstrapOut = new String(bootstrap.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, bootstrap.waitFor(), bootstrapOut);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI entry = URI.create("http://127.0.0.1:" + entryPort);
        try {
            assertEquals("v1", get(http, entry.resolve("/api/version")).body());

            saveBuildForProject(repository, "quick-deploy", "b2", v2Jar);
            AtomicBoolean sampling = new AtomicBoolean(true);
            List<String> failures = new CopyOnWriteArrayList<>();
            CompletableFuture<Void> requests = CompletableFuture.runAsync(() -> {
                while (sampling.get()) {
                    try {
                        var resp = get(http, entry.resolve("/api/version"));
                        if (resp.statusCode() != 200 || !List.of("v1", "v2").contains(resp.body())) {
                            failures.add("Unexpected: " + resp.statusCode() + " " + resp.body());
                        }
                        Thread.sleep(10);
                    } catch (Exception e) { failures.add(e.toString()); }
                }
            });
            try {
                RuntimeStatusInfo accepted = service.deploy("quick-deploy", deploy("b2"));
                assertEquals(AppStatus.STARTING, accepted.overallStatus());
                String deploymentId = accepted.nodes().get(0).deploymentId();
                assertNotNull(deploymentId);

                long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
                DeploymentRecord record = service.getDeployment("quick-deploy", deploymentId);
                while (!record.terminal && System.nanoTime() < deadline) {
                    Thread.sleep(100);
                    record = service.getDeployment("quick-deploy", deploymentId);
                }
                assertTrue(record.terminal && record.success, record.phase + ": " + record.message);
                assertEquals("v2", get(http, entry.resolve("/api/version")).body());
                assertEquals("b2", repository.getProjectOrThrow("quick-deploy").getCurrentDeployedBuildId());
                assertEquals(AppStatus.RUNNING, service.getStatus("quick-deploy").overallStatus());
            } finally {
                sampling.set(false);
                requests.get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertTrue(failures.isEmpty(), failures.toString());
        } finally {
            // Stop the managed console through the plugin CLI so no child JVM leaks after @TempDir cleanup.
            Path stopReq = temporary.resolve("stop.json");
            Files.writeString(stopReq, new ObjectMapper().writeValueAsString(Map.of(
                    "action", "stop",
                    "projectKey", RemotePluginDeploymentPlugin.projectKey(saved, node),
                    "drainTimeoutSeconds", 2,
                    "stopTimeoutSeconds", 2)));
            new ProcessBuilder(javaBin, "-jar", pluginJar.toString(),
                    "ctl", "--home", pluginHome.toString(), "--request", stopReq.toString()).start().waitFor();
        }
    }

    @Test
    void startConsoleScriptHonorsAppArgsRemotePluginHomeWithTrailingSlashAndRejectsOnlineChange() throws Exception {
        Path pluginJar = Path.of("remote-plugin/target/quick-deploy-remote-plugin.jar").toAbsolutePath();
        Assumptions.assumeTrue(Files.isRegularFile(pluginJar), "Build remote-plugin before the console integration suite");

        // Keep Unix domain socket path well within the 87-byte plugin home limit.
        Path customHome = Files.createTempDirectory("qdh-");
        pluginHome = customHome;
        Path distDir = temporary.resolve("dist");
        Files.createDirectories(distDir.resolve("plugins"));
        Files.createDirectories(distDir.resolve("self-update"));
        Files.copy(pluginJar, distDir.resolve("plugins/quick-deploy-remote-plugin.jar"));
        Path script = distDir.resolve("self-update/start-console.sh");
        Files.copy(Path.of("self-update/start-console.sh"), script);
        assertTrue(script.toFile().setExecutable(true));

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path v1Jar = compileConsoleFixtureJar("home-v1.jar", "v1");
        Path v2Jar = compileConsoleFixtureJar("home-v2.jar", "v2");
        Path consoleJar = distDir.resolve("quick-deploy-1.0.0.jar");
        Files.copy(v1Jar, consoleJar);

        Path deployDir = temporary.resolve("console-dir");
        int entryPort;
        try (ServerSocket socket = new ServerSocket(0)) { entryPort = socket.getLocalPort(); }

        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(temporary.resolve("ws-home").toString());
        properties.setRemotePluginHome(customHome.toString());
        properties.setRemotePluginJar(pluginJar.toString());
        properties.setPluginStartupTimeoutSeconds(15);
        properties.setPluginObservationSeconds(0);
        properties.setPluginDrainTimeoutSeconds(2);
        properties.setStopTimeoutSeconds(2);
        var repository = new WorkspaceRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        var service = new DeployService(repository, properties);

        RemoteServerConfig node = new RemoteServerConfig();
        node.setNodeType(DeployNodeType.LOCAL);
        node.setServerId("self");
        node.setRemoteDeployDir(deployDir.toString());
        node.setRemoteJavaBin(javaBin);
        node.setPluginJavaBin(javaBin);
        node.setEntryPort(entryPort);

        ProjectRequest project = new ProjectRequest();
        project.setProjectId("quick-deploy");
        project.setName("Console Self Update");
        project.setBuildTool(BuildTool.MAVEN);
        project.setDeploymentMode(DeploymentMode.REMOTE_PLUGIN);
        project.setConsoleSelfUpdate(true);
        project.setReadinessPath("/internal/self-update/ready");
        project.setJvmOpts("-Xmx64m");
        project.setAppArgs("--quick-deploy.remote-plugin-home=" + customHome + "/");
        project.setRemoteServers(List.of(node));
        ProjectConfig saved = new ProjectService(repository).saveOrUpdateProject(project);

        Path configJson = distDir.resolve("console.json");
        new ObjectMapper().registerModule(new JavaTimeModule()).writeValue(configJson.toFile(), saved);

        ProcessBuilder pb = new ProcessBuilder("bash", script.toString(), configJson.toString(), consoleJar.toString());
        pb.environment().put("JAVA_BIN", javaBin);
        pb.environment().remove("QUICK_DEPLOY_PLUGIN_HOME");
        pb.redirectErrorStream(true);
        Process started = pb.start();
        String startOut = new String(started.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, started.waitFor(), startOut);
        assertTrue(startOut.contains("Using plugin home: " + customHome), startOut);

        try {
            assertTrue(Files.exists(customHome.resolve("daemon.json")));
            assertTrue(Files.exists(customHome.resolve("control.sock")));
            String recordedJar = Files.readString(customHome.resolve("current.jar.path")).trim();
            assertTrue(recordedJar.startsWith(customHome + "/plugin-"), recordedJar);
            assertFalse(recordedJar.contains("//"), recordedJar);

            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            URI entry = URI.create("http://127.0.0.1:" + entryPort);
            assertEquals("v1", get(http, entry.resolve("/api/version")).body());

            saveBuildForProject(repository, "quick-deploy", "b2", v2Jar);

            // Changing remote-plugin-home online must fail fast with 400.
            DeployRequest mismatchedHome = deploy("b2");
            mismatchedHome.setCustomAppArgs("--quick-deploy.remote-plugin-home=/tmp/different-plugin-home");
            var mismatchEx = assertThrows(com.example.quickdeploy.common.BusinessException.class,
                    () -> service.deploy("quick-deploy", mismatchedHome));
            assertEquals(400, mismatchEx.getCode());

            // Matching remote-plugin-home (even with trailing slash) succeeds.
            RuntimeStatusInfo accepted = service.deploy("quick-deploy", deploy("b2"));
            assertEquals(AppStatus.STARTING, accepted.overallStatus());
            String deploymentId = accepted.nodes().get(0).deploymentId();
            long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
            DeploymentRecord record = service.getDeployment("quick-deploy", deploymentId);
            while (!record.terminal && System.nanoTime() < deadline) {
                Thread.sleep(100);
                record = service.getDeployment("quick-deploy", deploymentId);
            }
            assertTrue(record.terminal && record.success, record.phase + ": " + record.message);
            assertEquals("v2", get(http, entry.resolve("/api/version")).body());
        } finally {
            Path stopReq = temporary.resolve("stop-custom.json");
            Files.writeString(stopReq, new ObjectMapper().writeValueAsString(Map.of(
                    "action", "stop",
                    "projectKey", RemotePluginDeploymentPlugin.projectKey(saved, node),
                    "drainTimeoutSeconds", 2,
                    "stopTimeoutSeconds", 2)));
            new ProcessBuilder(javaBin, "-jar", pluginJar.toString(),
                    "ctl", "--home", customHome.toString(), "--request", stopReq.toString()).start().waitFor();
            if (Files.isRegularFile(customHome.resolve("daemon.json"))) {
                long daemonPid = new ObjectMapper().readTree(customHome.resolve("daemon.json").toFile()).path("pid").asLong();
                ProcessHandle.of(daemonPid).ifPresent(ProcessHandle::destroy);
                long dDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (ProcessHandle.of(daemonPid).map(ProcessHandle::isAlive).orElse(false)
                        && System.nanoTime() < dDeadline) Thread.sleep(20);
                ProcessHandle.of(daemonPid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
            }
            try (var walk = Files.walk(customHome)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
            pluginHome = null;
        }
    }

    private Path compileConsoleFixtureJar(String jarName, String version) throws Exception {
        Path srcDir = temporary.resolve("fixture-src-" + version);
        Path clsDir = temporary.resolve("fixture-cls-" + version);
        Files.createDirectories(srcDir);
        Files.createDirectories(clsDir);
        String source = """
                import com.sun.net.httpserver.HttpServer;
                import java.net.InetSocketAddress;
                import java.nio.charset.StandardCharsets;
                import java.util.concurrent.Executors;
                public class ConsoleFixture {
                    private static volatile String role = "WARMING";
                    private static final Object LOCK = new Object();
                    public static void main(String[] args) throws Exception {
                        int port = 0;
                        for (String a : args) if (a.startsWith("--server.port=")) port = Integer.parseInt(a.substring(14));
                        String secret = System.getenv("QUICK_DEPLOY_HANDOVER_SECRET");
                        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                        server.setExecutor(Executors.newCachedThreadPool());
                        server.createContext("/", ex -> {
                            String p = ex.getRequestURI().getPath();
                            if ("/internal/self-update/ready".equals(p)) {
                                byte[] b = "quick-deploy".getBytes(StandardCharsets.UTF_8);
                                ex.sendResponseHeaders(200, b.length);
                                try (var o = ex.getResponseBody()) { o.write(b); }
                                return;
                            }
                            if (p.startsWith("/internal/self-update/")) {
                                String hdr = ex.getRequestHeaders().getFirst("X-Handover-Secret");
                                if (secret == null || !secret.equals(hdr)) { ex.sendResponseHeaders(403, -1); ex.close(); return; }
                                String act = p.substring("/internal/self-update/".length());
                                synchronized (LOCK) {
                                    if ("pause".equals(act)) role = "WARMING".equals(role) ? "ABORTED" : "RETIRING";
                                    else if ("activate".equals(act)) role = "ACTIVE";
                                    LOCK.notifyAll();
                                }
                                ex.sendResponseHeaders(200, 0); ex.close();
                                return;
                            }
                            if (p.startsWith("/api/")) {
                                synchronized (LOCK) {
                                    while ("WARMING".equals(role)) { try { LOCK.wait(); } catch (InterruptedException e) { break; } }
                                }
                            }
                            byte[] b = "%s".getBytes(StandardCharsets.UTF_8);
                            ex.sendResponseHeaders(200, b.length);
                            try (var o = ex.getResponseBody()) { o.write(b); }
                        });
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
                        server.start();
                    }
                }
                """.formatted(version);
        Path javaFile = srcDir.resolve("ConsoleFixture.java");
        Files.writeString(javaFile, source);
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK compiler is required for integration test");
        assertEquals(0, compiler.run(null, null, null, "-d", clsDir.toString(), javaFile.toString()));

        Path jar = temporary.resolve(jarName);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "ConsoleFixture");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var stream = Files.walk(clsDir)) {
            for (Path p : stream.filter(Files::isRegularFile).toList()) {
                out.putNextEntry(new JarEntry(clsDir.relativize(p).toString().replace('\\', '/')));
                Files.copy(p, out);
                out.closeEntry();
            }
        }
        return jar;
    }

    private void saveBuildForProject(WorkspaceRepository repository, String projectId, String buildId, Path artifact) {
        BuildRecord record = new BuildRecord();
        record.setProjectId(projectId);
        record.setBuildId(buildId);
        record.setStatus(BuildStatus.SUCCESS);
        record.setArtifactPath(artifact.toString());
        record.setArtifactFileName(artifact.getFileName().toString());
        repository.saveBuildRecord(record);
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
