package com.example.quickdeploy.plugin;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.*;

class DeploymentEngineTest {
    @TempDir Path temporary;
    private final List<Long> childPids = new ArrayList<>();
    private DeploymentEngine engine;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    @AfterEach
    void cleanup() throws Exception {
        if (engine != null) engine.close();
        for (Long pid : childPids) ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
    }

    @Test
    void continuousHttpSurvivesPublishRollbackAndCandidateFailure() throws Exception {
        engine = new DeploymentEngine(temporary.resolve("home"));
        int port = unusedPort();
        Path app = executableJar();
        var first = deploy(app, "b1", "one", port);
        assertTrue(waitFor(first).success);
        childPids.add(status().pid());
        assertEquals("http", forwarded(port).body(), "Untrusted clients cannot claim HTTPS");

        AtomicBoolean sampling = new AtomicBoolean(true);
        List<String> failures = new CopyOnWriteArrayList<>();
        java.util.Set<String> versions = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.LongAdder samples = new java.util.concurrent.atomic.LongAdder();
        CompletableFuture<Void> requests = CompletableFuture.allOf(java.util.stream.IntStream.range(0, 4)
                .mapToObj(ignored -> CompletableFuture.runAsync(() -> {
            while (sampling.get()) {
                try {
                    var response = get(port, "/");
                    samples.increment();
                    if (response.statusCode() != 200) failures.add("HTTP " + response.statusCode());
                    else versions.add(response.body());
                    Thread.sleep(5);
                } catch (Exception e) { failures.add(e.toString()); }
            }
        })).toArray(CompletableFuture[]::new));
        try {
            Protocol.Request second = request(app, "b2", "two", port);
            second.trustedProxyAddresses = new ArrayList<>(List.of("127.0.0.1"));
            assertTrue(waitFor((Protocol.Deployment) engine.handle(second)).success);
            childPids.add(status().pid());
            assertEquals("two", get(port, "/").body());
            assertEquals("https", forwarded(port).body(), "Trusted gateways retain the external scheme");
            var post = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/echo"))
                    .POST(HttpRequest.BodyPublishers.ofString("payload")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals("two:payload", post.body());
            assertTrue(waitFor(deploy(app, "b1", "one", port)).success);
            childPids.add(status().pid());
            Protocol.Request failing = request(app, "b3", "bad", port);
            failing.appArgs.add("--fail-health=true");
            failing.startupTimeoutSeconds = 2;
            Protocol.Deployment failed = waitFor((Protocol.Deployment) engine.handle(failing));
            assertFalse(failed.success);
            assertEquals("b1", status().buildId());
            assertEquals("one", get(port, "/").body());
            Protocol.Request unstable = request(app, "b4", "unstable", port);
            unstable.appArgs.add("--fail-after-health-count=3");
            unstable.observationSeconds = 1;
            Protocol.Deployment reverted = waitFor((Protocol.Deployment) engine.handle(unstable));
            assertFalse(reverted.success);
            assertEquals("ROLLED_BACK", reverted.phase);
            assertEquals("b1", status().buildId());
            assertEquals("one", get(port, "/").body());
        } finally {
            sampling.set(false);
            requests.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertTrue(failures.isEmpty(), failures.toString());
        assertTrue(versions.contains("one"));
        assertTrue(versions.contains("two"));
        assertTrue(samples.sum() > 100, "Continuous concurrent requests must span all release phases");
    }

    @Test
    void inFlightRequestCompletesOnOldInstanceAndIdempotentSubmitDoesNotDuplicateWork() throws Exception {
        engine = new DeploymentEngine(temporary.resolve("home"));
        int port = unusedPort();
        Path app = executableJar();
        Path signal = temporary.resolve("slow-entered");
        Protocol.Request first = request(app, "b1", "one", port);
        first.appArgs.add("--signal=" + signal);
        first.appArgs.add("--slow-ms=6000");
        assertTrue(waitFor((Protocol.Deployment) engine.handle(first)).success);
        long oldPid = status().pid();
        childPids.add(oldPid);
        var slow = http.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/slow")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (!Files.exists(signal) && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(Files.exists(signal));

        Protocol.Request next = request(app, "b2", "two", port);
        next.drainTimeoutSeconds = 1;
        Protocol.Deployment submission = (Protocol.Deployment) engine.handle(next);
        assertEquals(submission.deploymentId, ((Protocol.Deployment) engine.handle(next)).deploymentId);
        Protocol.Deployment published = waitFor(submission);
        childPids.add(status().pid());
        assertTrue(published.success, published.message);
        assertTrue(status().pendingCleanup(), "A slow in-flight request retains its old instance");
        assertTrue(ProcessHandle.of(oldPid).map(ProcessHandle::isAlive).orElse(false));
        assertThrows(IllegalStateException.class, () -> deploy(app, "b3", "three", port));
        assertEquals("two", get(port, "/").body());
        var response = slow.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("one", response.body());
        assertTrue(waitFor(deploy(app, "b3", "three", port)).success);
        childPids.add(status().pid());
        assertFalse(ProcessHandle.of(oldPid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void managedSpringBootPropertiesAreInjectedExactlyOnce() {
        Protocol.Request request = new Protocol.Request();
        request.javaBin = "java";
        request.jvmArgs = List.of("-Xmx64m", "-Dserver.port=1234", "-Dserver.ssl.enabled=true",
                "-Dserver.forward-headers-strategy=native", "-Dserver.shutdown=immediate");
        request.appArgs = List.of("--server.port", "2345", "--server.address=0.0.0.0",
                "--server.shutdown=immediate", "--server.ssl.enabled", "true",
                "--spring.lifecycle.timeout-per-shutdown-phase=1s", "--server.forward-headers-strategy=native",
                "--spring.profiles.active=prod");
        request.stopTimeoutSeconds = 20;
        Protocol.Instance instance = new Protocol.Instance();
        instance.port = 3456;
        List<String> command = DeploymentEngine.command(request, instance, Path.of("/tmp/app.jar"));
        assertTrue(command.contains("-Xmx64m"));
        assertTrue(command.contains("--spring.profiles.active=prod"));
        for (String expected : List.of("--server.port=3456", "--server.address=127.0.0.1",
                "--server.ssl.enabled=false", "--server.shutdown=graceful",
                "--spring.lifecycle.timeout-per-shutdown-phase=20s", "--server.forward-headers-strategy=framework")) {
            String key = expected.substring(0, expected.indexOf('='));
            assertEquals(List.of(expected), command.stream().filter(arg -> arg.startsWith(key + "=") || arg.equals(key)).toList());
        }
        assertTrue(command.stream().noneMatch(arg -> arg.startsWith("-Dserver.")));
    }

    @Test
    void interruptedCandidateIsRecordedAndCanBeSafelyRecoveredByExplicitStop() throws Exception {
        Path home = temporary.resolve("home");
        engine = new DeploymentEngine(home);
        int port = unusedPort();
        Path app = executableJar();
        assertTrue(waitFor(deploy(app, "b1", "one", port)).success);
        childPids.add(status().pid());
        Protocol.Request next = request(app, "b2", "two", port);
        next.appArgs.add("--startup-delay-ms=5000");
        Protocol.Deployment task = (Protocol.Deployment) engine.handle(next);
        Path stateFile = home.resolve("projects/test-app.json");
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        long candidatePid = 0;
        while (System.nanoTime() < deadline) {
            candidatePid = JsonStore.JSON.readTree(stateFile.toFile()).path("candidate").path("pid").asLong();
            if (candidatePid > 0) break;
            Thread.sleep(10);
        }
        assertTrue(candidatePid > 0);
        childPids.add(candidatePid);
        engine.close();
        engine = new DeploymentEngine(home);
        Protocol.Request query = new Protocol.Request();
        query.action = "deployment";
        query.deploymentId = task.deploymentId;
        query.projectKey = "test-app";
        Protocol.Deployment interrupted = (Protocol.Deployment) engine.handle(query);
        assertTrue(interrupted.terminal);
        assertEquals("INTERRUPTED", interrupted.phase);
        assertEquals("one", get(port, "/").body());
        assertTrue(status().pendingCleanup());
        assertThrows(IllegalStateException.class, () -> deploy(app, "b3", "three", port));
        Protocol.Request stop = new Protocol.Request();
        stop.action = "stop";
        stop.projectKey = "test-app";
        stop.drainTimeoutSeconds = 1;
        stop.stopTimeoutSeconds = 2;
        Protocol.Status stopped = (Protocol.Status) engine.handle(stop);
        assertFalse(stopped.running());
        assertFalse(stopped.pendingCleanup());
    }

    @Test
    void restartRestoresTheActualActiveVersionAndRejectsChangedImmutableBuild() throws Exception {
        Path home = temporary.resolve("home");
        engine = new DeploymentEngine(home);
        int port = unusedPort();
        Path app = executableJar();
        assertTrue(waitFor(deploy(app, "b1", "one", port)).success);
        long pid = status().pid();
        childPids.add(pid);
        engine.close();
        engine = new DeploymentEngine(home);
        assertEquals(pid, status().pid());
        assertEquals("one", get(port, "/").body());
        Path changed = temporary.resolve("changed.jar");
        Files.writeString(changed, "not-the-same-archive");
        var rejected = waitFor(deploy(changed, "b1", "bad", port));
        assertFalse(rejected.success);
        assertEquals(pid, status().pid());
        assertEquals("one", get(port, "/").body());
    }

    private Protocol.Deployment deploy(Path app, String build, String label, int port) throws Exception {
        return (Protocol.Deployment) engine.handle(request(app, build, label, port));
    }

    private Protocol.Request request(Path app, String build, String label, int port) throws Exception {
        Protocol.Request request = new Protocol.Request();
        request.action = "deploy";
        request.projectKey = "test-app";
        request.deploymentId = UUID.randomUUID().toString();
        request.buildId = build;
        request.artifactPath = app.toString();
        request.artifactSha256 = JsonStore.sha256(app);
        request.deployDir = temporary.resolve("application").toString();
        request.kind = "JAVA";
        request.entryPort = port;
        request.javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        request.readinessPath = "/health";
        request.jvmArgs = new ArrayList<>(List.of("-Xmx64m"));
        request.appArgs = new ArrayList<>(List.of("--label=" + label, "--server.port=1"));
        request.startupTimeoutSeconds = 10;
        request.observationSeconds = 0;
        request.drainTimeoutSeconds = 3;
        request.stopTimeoutSeconds = 2;
        return request;
    }

    private Protocol.Status status() throws Exception {
        Protocol.Request request = new Protocol.Request();
        request.action = "status";
        request.projectKey = "test-app";
        return (Protocol.Status) engine.handle(request);
    }

    private Protocol.Deployment waitFor(Protocol.Deployment deployment) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        Protocol.Request request = new Protocol.Request();
        request.action = "deployment";
        request.deploymentId = deployment.deploymentId;
        request.projectKey = "test-app";
        do {
            Protocol.Deployment current = (Protocol.Deployment) engine.handle(request);
            if (current.terminal) return current;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        fail("Deployment did not finish: " + deployment.deploymentId);
        return null;
    }

    private HttpResponse<String> get(int port, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> forwarded(int port) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/forwarded"))
                .header("X-Forwarded-Proto", "https").header("X-Forwarded-Host", "example.test")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private Path executableJar() throws Exception {
        Path jar = temporary.resolve("fixture.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, FixtureApplication.class.getName());
        String resource = FixtureApplication.class.getName().replace('.', '/') + ".class";
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var bytes = FixtureApplication.class.getClassLoader().getResourceAsStream(resource)) {
            output.putNextEntry(new JarEntry(resource));
            bytes.transferTo(output);
            output.closeEntry();
        }
        return jar;
    }

    private int unusedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }
}
