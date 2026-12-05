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
    void consoleSelfUpdateZeroDowntimeHandoverWaitsForBackgroundWorkAndBlocksInternalRoutes() throws Exception {
        engine = new DeploymentEngine(temporary.resolve("home"));
        int port = unusedPort();
        Path app = executableJar();
        Protocol.Request first = consoleRequest(app, "b1", "one", port);
        Path bgDone = temporary.resolve("v1-bg-done");
        first.appArgs.add("--bg-done-file=" + bgDone);
        first.observationSeconds = 1;
        first.drainTimeoutSeconds = 1;
        assertTrue(waitFor((Protocol.Deployment) engine.handle(first)).success);
        long v1Pid = status().pid();
        childPids.add(v1Pid);

        // Internal handover routes must never be exposed on the public entry port.
        for (String internalPath : List.of("/internal/self-update/ready", "//internal/self-update/ready",
                "/a/../internal/self-update/pause", "/internal/self-update;v=1/ready")) {
            assertEquals(404, get(port, internalPath).statusCode(), "Expected 404 for " + internalPath);
        }
        var postInternal = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/internal/self-update/activate"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(404, postInternal.statusCode());

        // Start a background task on v1 that outlives drainTimeoutSeconds (1s).
        assertEquals("one:bg-started", get(port, "/api/bg?ms=2200").body());

        AtomicBoolean sampling = new AtomicBoolean(true);
        List<String> failures = new CopyOnWriteArrayList<>();
        java.util.Set<String> versions = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.LongAdder samples = new java.util.concurrent.atomic.LongAdder();
        CompletableFuture<Void> requests = CompletableFuture.allOf(java.util.stream.IntStream.range(0, 4)
                .mapToObj(i -> CompletableFuture.runAsync(() -> {
                    String path = (i % 2 == 0) ? "/" : "/api/ping";
                    while (sampling.get()) {
                        try {
                            var response = get(port, path);
                            samples.increment();
                            if (response.statusCode() != 200) failures.add(path + " HTTP " + response.statusCode());
                            else versions.add(response.body());
                            Thread.sleep(5);
                        } catch (Exception e) { failures.add(path + " " + e); }
                    }
                })).toArray(CompletableFuture[]::new));
        Path v2Activated = temporary.resolve("v2-activated");
        try {
            Protocol.Request second = consoleRequest(app, "b2", "two", port);
            second.appArgs.add("--activated-file=" + v2Activated);
            second.observationSeconds = 1;
            second.drainTimeoutSeconds = 1;
            Protocol.Deployment published = waitFor((Protocol.Deployment) engine.handle(second));
            assertTrue(published.success, published.message);
            childPids.add(status().pid());
            assertEquals("b2", status().buildId());
            assertFalse(status().pendingCleanup());
            assertEquals("two", get(port, "/api/ping").body());
        } finally {
            sampling.set(false);
            requests.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertTrue(failures.isEmpty(), failures.toString());
        assertTrue(versions.contains("one"));
        assertTrue(versions.contains("two"));
        assertTrue(samples.sum() > 50);
        assertTrue(Files.exists(bgDone));
        assertTrue(Files.exists(v2Activated));
        long bgFinishedNanos = Long.parseLong(Files.readString(bgDone).split(":")[1]);
        long v2ActivatedNanos = Long.parseLong(Files.readString(v2Activated).split(":")[1]);
        assertTrue(v2ActivatedNanos >= bgFinishedNanos, "Candidate must not activate before old background jobs finish");
        assertFalse(ProcessHandle.of(v1Pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void consoleSelfUpdateRollsBackAndAbortsWaitingApiRequestsOnFailure() throws Exception {
        engine = new DeploymentEngine(temporary.resolve("home"));
        int port = unusedPort();
        Path app = executableJar();
        Protocol.Request first = consoleRequest(app, "b1", "one", port);
        assertTrue(waitFor((Protocol.Deployment) engine.handle(first)).success);
        long v1Pid = status().pid();
        childPids.add(v1Pid);

        // Candidate fails readiness check before traffic cutover.
        Protocol.Request badReady = consoleRequest(app, "b2", "bad", port);
        badReady.appArgs.add("--fail-health=true");
        badReady.startupTimeoutSeconds = 2;
        Protocol.Deployment failedReady = waitFor((Protocol.Deployment) engine.handle(badReady));
        assertFalse(failedReady.success);
        assertEquals("one", get(port, "/api/ping").body());
        assertFalse(status().pendingCleanup());

        // Candidate passes readiness & observation, cuts traffic, then fails activation while /api/* requests wait.
        assertEquals("one:bg-started", get(port, "/api/bg?ms=800").body());
        Protocol.Request badActivate = consoleRequest(app, "b3", "bad-act", port);
        badActivate.appArgs.add("--fail-activate=true");
        badActivate.observationSeconds = 1;
        badActivate.drainTimeoutSeconds = 15;
        Protocol.Deployment actSubmission = (Protocol.Deployment) engine.handle(badActivate);

        // Wait until traffic switches to b3 (or deployment finishes), firing concurrent /api/ping calls.
        List<CompletableFuture<Integer>> apiResponses = new ArrayList<>();
        long waitCutover = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < waitCutover) {
            Protocol.Deployment cur = (Protocol.Deployment) engine.handle(query(actSubmission.deploymentId));
            if ("SWITCHING".equals(cur.phase) || "DRAINING".equals(cur.phase)) {
                for (int i = 0; i < 4; i++) {
                    apiResponses.add(http.sendAsync(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/ping"))
                                    .timeout(Duration.ofSeconds(4)).GET().build(),
                            HttpResponse.BodyHandlers.discarding()).thenApply(HttpResponse::statusCode));
                }
                break;
            }
            if (cur.terminal) break;
            Thread.sleep(20);
        }

        long startWait = System.nanoTime();
        Protocol.Deployment rolledBack = waitFor(actSubmission);
        long elapsedMs = Duration.ofNanos(System.nanoTime() - startWait).toMillis();
        assertFalse(rolledBack.success);
        assertEquals("ROLLED_BACK", rolledBack.phase);
        assertTrue(elapsedMs < 8000, "Rollback must abort warming candidate instead of waiting full drainTimeoutSeconds: " + elapsedMs + "ms");
        for (var future : apiResponses) {
            int code = future.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(code == 503 || code == 200, "Unexpected status during rollback: " + code);
        }
        assertEquals("b1", status().buildId());
        assertFalse(status().pendingCleanup());
        assertEquals("one", get(port, "/api/ping").body());
        assertEquals(v1Pid, status().pid());
    }

    @Test
    void consoleSelfUpdateActivatesCandidateIfOldConsoleExitsDuringDrain() throws Exception {
        engine = new DeploymentEngine(temporary.resolve("home"));
        int port = unusedPort();
        Path app = executableJar();
        Protocol.Request first = consoleRequest(app, "b1", "one", port);
        assertTrue(waitFor((Protocol.Deployment) engine.handle(first)).success);
        long v1Pid = status().pid();
        childPids.add(v1Pid);
        assertEquals("one:bg-started", get(port, "/api/bg?ms=8000").body());

        Protocol.Request second = consoleRequest(app, "b2", "two", port);
        Protocol.Deployment submission = (Protocol.Deployment) engine.handle(second);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Protocol.Deployment cur = (Protocol.Deployment) engine.handle(query(submission.deploymentId));
            if ("DRAINING".equals(cur.phase)) {
                ProcessHandle.of(v1Pid).ifPresent(ProcessHandle::destroyForcibly);
                break;
            }
            if (cur.terminal) break;
            Thread.sleep(20);
        }
        Protocol.Deployment finished = waitFor(submission);
        assertTrue(finished.success, finished.message);
        childPids.add(status().pid());
        assertEquals("two", get(port, "/api/ping").body());
    }

    @Test
    void consoleSelfUpdateSupportsDaemonRestartRecoveryAndStop() throws Exception {
        Path home = temporary.resolve("home");
        engine = new DeploymentEngine(home);
        int port = unusedPort();
        Path app = executableJar();
        Protocol.Request first = consoleRequest(app, "b1", "one", port);
        assertTrue(waitFor((Protocol.Deployment) engine.handle(first)).success);
        long v1Pid = status().pid();
        childPids.add(v1Pid);
        assertEquals("one:bg-started", get(port, "/api/bg?ms=1200").body());

        Protocol.Request second = consoleRequest(app, "b2", "two", port);
        second.observationSeconds = 1;
        Protocol.Deployment submission = (Protocol.Deployment) engine.handle(second);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            Protocol.Deployment cur = (Protocol.Deployment) engine.handle(query(submission.deploymentId));
            if ("DRAINING".equals(cur.phase)) break;
            if (cur.terminal) break;
            Thread.sleep(20);
        }
        // Simulate plugin daemon restart while v2 is active/warming and v1 is retiring.
        engine.close();
        engine = new DeploymentEngine(home);
        long waitRecovery = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < waitRecovery && status().pendingCleanup()) Thread.sleep(50);
        assertFalse(status().pendingCleanup());
        assertEquals("b2", status().buildId());
        long v2Pid = status().pid();
        childPids.add(v2Pid);
        assertEquals("two", get(port, "/api/ping").body());
        assertFalse(ProcessHandle.of(v1Pid).map(ProcessHandle::isAlive).orElse(false));

        Protocol.Request stop = new Protocol.Request();
        stop.action = "stop";
        stop.projectKey = "test-app";
        stop.drainTimeoutSeconds = 2;
        stop.stopTimeoutSeconds = 2;
        Protocol.Status stopped = (Protocol.Status) engine.handle(stop);
        assertFalse(stopped.running());
        assertFalse(stopped.pendingCleanup());
        assertFalse(ProcessHandle.of(v2Pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void consoleSelfUpdateValidationAndSecretHandling() throws Exception {
        engine = new DeploymentEngine(temporary.resolve("home"));
        int port = unusedPort();
        Path app = executableJar();

        Protocol.Request wrongReadiness = consoleRequest(app, "b1", "one", port);
        wrongReadiness.readinessPath = "/health";
        assertThrows(IllegalArgumentException.class, () -> engine.handle(wrongReadiness));

        Protocol.Request staticConsole = consoleRequest(app, "b1", "one", port);
        staticConsole.kind = "STATIC";
        assertThrows(IllegalArgumentException.class, () -> engine.handle(staticConsole));

        assertTrue(waitFor((Protocol.Deployment) engine.handle(consoleRequest(app, "b1", "one", port))).success);
        childPids.add(status().pid());

        // Cannot flip consoleSelfUpdate=false on a managed console project.
        Protocol.Request flip = request(app, "b2", "two", port);
        flip.consoleSelfUpdate = false;
        assertThrows(IllegalArgumentException.class, () -> engine.handle(flip));

        // Command line never carries handover secret and strips user-supplied overrides.
        Protocol.Request cmdReq = consoleRequest(app, "b2", "two", port);
        cmdReq.jvmArgs = List.of("-Xmx64m", "-Dquick-deploy.handover-secret=leaked-jvm");
        cmdReq.appArgs = List.of("--quick-deploy.handover-secret=leaked-1", "--quick-deploy.handover-secret", "leaked-2", "--keep=yes");
        Protocol.Instance inst = new Protocol.Instance();
        inst.port = 19090;
        inst.handoverSecret = "real-secret";
        List<String> cmd = DeploymentEngine.command(cmdReq, inst, Path.of("/tmp/console.jar"));
        assertTrue(cmd.contains("--keep=yes"));
        assertTrue(cmd.stream().noneMatch(a -> a.contains("handover-secret") || a.contains("leaked") || a.contains("real-secret")));
    }

    private Protocol.Request consoleRequest(Path app, String build, String label, int port) throws Exception {
        Protocol.Request request = request(app, build, label, port);
        request.consoleSelfUpdate = true;
        request.readinessPath = "/internal/self-update/ready";
        request.observationSeconds = 0;
        return request;
    }

    private Protocol.Request query(String deploymentId) {
        Protocol.Request request = new Protocol.Request();
        request.action = "deployment";
        request.deploymentId = deploymentId;
        request.projectKey = "test-app";
        return request;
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
