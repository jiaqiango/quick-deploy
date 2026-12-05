package com.example.quickdeploy.plugin;

import com.example.quickdeploy.plugin.Protocol.*;
import io.undertow.Undertow;
import io.undertow.server.DefaultByteBufferPool;
import io.undertow.server.HttpHandler;
import io.undertow.server.handlers.proxy.LoadBalancingProxyClient;
import io.undertow.server.handlers.proxy.ProxyHandler;
import org.xnio.*;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Owns process lifecycle and immutable routes. Public requests never wait for a deployment lock. */
public final class DeploymentEngine implements AutoCloseable {
    private final Path home;
    private final ConcurrentMap<String, Project> projects = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deployment> deployments = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "qd-deployment"); thread.setDaemon(true); return thread;
    });
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final XnioWorker worker;
    private final DefaultByteBufferPool buffers = new DefaultByteBufferPool(true, 16384);
    private volatile boolean closing;
    private static final Set<String> MANAGED_PROPERTIES = Set.of(
            "server.port", "server.address", "server.ssl.enabled", "server.shutdown",
            "server.forward-headers-strategy", "spring.lifecycle.timeout-per-shutdown-phase",
            "quick-deploy.handover-secret");

    private static final class Route {
        final Instance instance;
        final HttpHandler handler;
        final AtomicInteger inFlight = new AtomicInteger();
        final Runnable close;
        Route(Instance instance, HttpHandler handler) { this(instance, handler, () -> { }); }
        Route(Instance instance, HttpHandler handler, Runnable close) { this.instance = instance; this.handler = handler; this.close = close; }
    }
    private static final class Project {
        final ProjectState state;
        final Object routeLock = new Object();
        final Map<Instance, Route> retiredRoutes = new IdentityHashMap<>();
        Route route;
        Undertow server;
        boolean busy;
        Project(ProjectState state) { this.state = state; }
    }

    public DeploymentEngine(Path home) throws IOException {
        this.home = home.toAbsolutePath().normalize();
        JsonStore.privateDirectory(this.home);
        JsonStore.privateDirectory(this.home.resolve("projects"));
        JsonStore.privateDirectory(this.home.resolve("deployments"));
        worker = Xnio.getInstance().createWorker(OptionMap.builder()
                .set(Options.WORKER_IO_THREADS, 2).set(Options.WORKER_TASK_CORE_THREADS, 4)
                .set(Options.WORKER_TASK_MAX_THREADS, 32).set(Options.THREAD_DAEMON, true).getMap());
        try { restore(); } catch (Exception failure) { close(); throw failure; }
    }

    public Object handle(Request request) throws Exception {
        if (request == null || request.action == null) throw new IllegalArgumentException("action is required");
        return switch (request.action) {
            case "ping" -> Map.of("version", "1.0.0", "protocolVersion", 1);
            case "deploy" -> submit(request);
            case "status" -> status(request.projectKey);
            case "deployment" -> {
                Deployment job = deployments.get(validId(request.deploymentId));
                if (job == null) throw new IllegalArgumentException("Deployment not found: " + request.deploymentId);
                if (request.projectKey != null && !request.projectKey.equals(job.projectKey))
                    throw new IllegalArgumentException("Deployment belongs to another project");
                yield snapshot(job);
            }
            case "stop" -> stop(request);
            default -> throw new IllegalArgumentException("Unknown action: " + request.action);
        };
    }

    private synchronized Deployment submit(Request request) throws Exception {
        validate(request);
        String fingerprint = JsonStore.fingerprint(request);
        Deployment previous = deployments.get(request.deploymentId);
        if (previous != null) {
            if (!fingerprint.equals(previous.requestFingerprint)) throw new IllegalArgumentException("Deployment ID already used for another request");
            return snapshot(previous);
        }
        Project project = projects.get(request.projectKey);
        if (project == null) {
            ProjectState state = new ProjectState();
            state.projectKey = request.projectKey; state.deployDir = request.deployDir;
            state.entryPort = request.entryPort; state.kind = request.kind;
            state.consoleSelfUpdate = request.consoleSelfUpdate;
            state.trustedProxyAddresses = List.copyOf(request.trustedProxyAddresses);
            project = new Project(state);
            ensurePortAvailable(project);
            startListener(project);
            projects.put(state.projectKey, project);
            persist(project);
        }
        synchronized (project) {
            if (project.busy) throw new IllegalStateException("Another deployment or stop is in progress");
            if (!project.state.deployDir.equals(request.deployDir) || project.state.entryPort != request.entryPort
                    || !project.state.kind.equals(request.kind))
                throw new IllegalArgumentException("Changing a registered project's directory, kind or entry port requires a new project key");
            boolean existingSelfUpdate = project.state.consoleSelfUpdate
                    || (project.state.active != null && project.state.active.handoverSecret != null);
            if (existingSelfUpdate != request.consoleSelfUpdate)
                throw new IllegalArgumentException("Cannot change consoleSelfUpdate mode on an existing project key");
            cleanupRetired(project, request.stopTimeoutSeconds);
            if (!project.state.retired.isEmpty()) throw new IllegalStateException("Previous instance is still draining or could not stop; stop/reconcile it before another deployment");
            Deployment job = new Deployment();
            job.deploymentId = request.deploymentId; job.projectKey = request.projectKey;
            job.buildId = request.buildId; job.requestFingerprint = fingerprint;
            job.phase = "PREPARING"; job.message = "Preparing candidate"; job.updatedAt = System.currentTimeMillis();
            writeJob(job); deployments.put(job.deploymentId, job);
            synchronized (project.routeLock) {
                project.state.deploymentId = job.deploymentId; project.state.phase = job.phase; persist(project);
            }
            project.busy = true;
            Project selected = project;
            executor.submit(() -> deploy(selected, request, job));
            return snapshot(job);
        }
    }

    private void deploy(Project project, Request request, Deployment job) {
        Route old;
        synchronized (project.routeLock) { old = project.route; }
        Route candidate = null;
        boolean switched = false;
        boolean verifiedCutover = false;
        try {
            Path artifact = archive(request);
            Instance instance = new Instance();
            if (request.consoleSelfUpdate) instance.handoverSecret = UUID.randomUUID().toString();
            instance.buildId = request.buildId; instance.kind = request.kind;
            instance.artifactPath = artifact.toString(); instance.artifactSha256 = request.artifactSha256;
            Path log = Path.of(request.deployDir).resolve("logs").resolve("plugin-" + request.deploymentId + ".log");
            Files.createDirectories(log.getParent()); instance.logPath = log.toString();
            if ("STATIC".equals(request.kind)) {
                instance.releasePath = StaticSite.prepare(artifact,
                        Path.of(request.deployDir).resolve(".quickdeploy/static-releases"), request.buildId).toString();
                candidate = route(instance);
                synchronized (project.routeLock) { project.state.candidate = instance; persist(project); }
            } else {
                phase(project, job, "STARTING", "Starting candidate on an internal loopback port");
                instance.port = availablePort();
                List<String> command = command(request, instance, artifact);
                ProcessBuilder pb = new ProcessBuilder(command).directory(Path.of(request.deployDir).toFile())
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
                if (request.consoleSelfUpdate) pb.environment().put("QUICK_DEPLOY_HANDOVER_SECRET", instance.handoverSecret);
                else pb.environment().remove("QUICK_DEPLOY_HANDOVER_SECRET");
                Process process = pb.start();
                instance.pid = process.pid();
                instance.startedAt = process.toHandle().info().startInstant().orElseThrow().toEpochMilli();
                candidate = route(instance);
                synchronized (project.routeLock) { project.state.candidate = instance; persist(project); }
                waitReady(instance, request);
            }
            if (request.consoleSelfUpdate) {
                phase(project, job, "OBSERVING", "Warming console before changing traffic");
                observe(candidate.instance, request);
                if (old != null && !consoleCommand(old.instance, "pause"))
                    throw new IOException("Old console does not support safe handover; perform the documented initial migration");
            }
            phase(project, job, "READY", "Candidate passed readiness checks");
            synchronized (project.routeLock) {
                List<String> oldTrust = project.state.trustedProxyAddresses;
                String oldPhase = project.state.phase;
                project.state.active = candidate.instance; project.state.candidate = null;
                project.state.trustedProxyAddresses = List.copyOf(request.trustedProxyAddresses);
                if (old != null) { project.state.retired.add(old.instance); project.retiredRoutes.put(old.instance, old); }
                project.state.phase = "SWITCHING";
                try { persist(project); }
                catch (IOException storageFailure) {
                    // A failed commit must never make cleanup treat the still-serving route as retired.
                    project.state.active = old == null ? null : old.instance;
                    project.state.candidate = candidate.instance;
                    project.state.trustedProxyAddresses = oldTrust; project.state.phase = oldPhase;
                    if (old != null) { project.state.retired.remove(old.instance); project.retiredRoutes.remove(old.instance); }
                    throw storageFailure;
                }
                project.route = candidate; switched = true;
            }
            phase(project, job, "SWITCHING", "New requests now use the candidate");
            if ("JAVA".equals(request.kind) && !request.consoleSelfUpdate) {
                phase(project, job, "OBSERVING", "Checking candidate health after cutover");
                observe(candidate.instance, request);
            }
            if (request.consoleSelfUpdate) {
                phase(project, job, "DRAINING", "Waiting for old console HTTP requests and queued/background jobs");
                while (!closing && old != null && alive(old.instance)
                        && (old.inFlight.get() != 0 || !consoleCommand(old.instance, "idle"))) {
                    if (!alive(candidate.instance)) throw new IOException("Candidate console exited before activation");
                    Thread.sleep(100);
                }
                if (closing) return;
                if (!consoleCommand(candidate.instance, "activate")) throw new IOException("Cannot activate new console");
            }
            verifiedCutover = true;
            if (!request.consoleSelfUpdate) {
                phase(project, job, "DRAINING", "Waiting for previous requests to complete");
                if (old != null) {
                    waitDrained(old, request.drainTimeoutSeconds);
                }
            }
            if (old != null) {
                cleanupRetired(project, request.stopTimeoutSeconds);
            }
            complete(project, job, "SUCCEEDED", true, project.state.retired.isEmpty()
                    ? "Deployment succeeded" : "Deployment succeeded; previous instance pending cleanup (not forcibly terminated)");
        } catch (Exception failure) {
            if (closing) return;
            if (verifiedCutover) {
                // Cleanup/journal failures happen after the old process may have exited. Never route back to it.
                synchronized (project.routeLock) { project.state.phase = "SUCCEEDED"; }
                synchronized (job) {
                    job.phase = "SUCCEEDED"; job.success = true;
                    job.message = "New version is serving; cleanup or state persistence needs inspection: " + failure.getMessage();
                }
                try { synchronized (project.routeLock) { persist(project); } writeJob(job); } catch (IOException ignored) { }
                return;
            }
            if (switched && old != null && "JAVA".equals(old.instance.kind) && !alive(old.instance)) {
                // The previous process may have failed independently; never switch traffic to a dead PID.
                synchronized (job) {
                    job.phase = "FAILED"; job.success = false;
                    job.message = failure.getMessage() + "; previous instance is no longer alive, automatic rollback is unavailable";
                }
                synchronized (project.routeLock) { project.state.phase = "FAILED"; }
                try { synchronized (project.routeLock) { persist(project); } writeJob(job); } catch (IOException ignored) { }
                return;
            }
            try {
                if (request.consoleSelfUpdate && old != null) consoleCommand(old.instance, "activate");
                if (request.consoleSelfUpdate && candidate != null) consoleCommand(candidate.instance, "pause");
                if (switched && old != null) {
                    synchronized (project.routeLock) {
                        project.state.active = old.instance;
                        project.state.retired.remove(old.instance); project.retiredRoutes.remove(old.instance);
                        project.state.retired.add(candidate.instance); project.retiredRoutes.put(candidate.instance, candidate);
                        persist(project); project.route = old;
                    }
                    waitDrained(candidate, request.drainTimeoutSeconds);
                } else if (switched) {
                    synchronized (project.routeLock) {
                        project.state.active = null;
                        project.state.retired.add(candidate.instance); project.retiredRoutes.put(candidate.instance, candidate);
                        persist(project); project.route = null;
                    }
                    waitDrained(candidate, request.drainTimeoutSeconds);
                } else if (candidate != null) {
                    synchronized (project.routeLock) {
                        project.state.retired.add(candidate.instance); project.retiredRoutes.put(candidate.instance, candidate);
                    }
                }
                synchronized (project.routeLock) { project.state.candidate = null; }
                cleanupRetired(project, request.stopTimeoutSeconds);
                complete(project, job, switched && old != null ? "ROLLED_BACK" : "FAILED", false,
                        failure.getClass().getSimpleName() + ": " + failure.getMessage());
            } catch (Exception cleanupFailure) {
                synchronized (project.routeLock) {
                    project.state.active = project.route == null ? null : project.route.instance;
                }
                job.message = failure.getMessage() + "; recovery requires inspection: " + cleanupFailure.getMessage();
                job.phase = "FAILED"; job.success = false;
                try { writeJob(job); synchronized (project.routeLock) { persist(project); } } catch (IOException ignored) { }
            }
        } finally {
            synchronized (project) {
                project.busy = false;
                if (!closing) synchronized (job) {
                    job.terminal = true;
                    try { writeJob(job); } catch (IOException failure) { job.message += "; journal write failed: " + failure.getMessage(); }
                }
            }
        }
    }

    private Route route(Instance instance) throws IOException {
        if ("STATIC".equals(instance.kind)) return new Route(instance,
                StaticSite.handler(Path.of(instance.releasePath), Path.of(instance.releasePath).getParent()));
        URI backend = URI.create("http://127.0.0.1:" + instance.port);
        LoadBalancingProxyClient client = new LoadBalancingProxyClient()
                .addHost(backend).setConnectionsPerThread(20);
        HttpHandler handler = ProxyHandler.builder().setProxyClient(client).setMaxConnectionRetries(0)
                .setReuseXForwarded(true).setRewriteHostHeader(false).build();
        return new Route(instance, handler, () -> client.removeHost(backend));
    }

    private void startListener(Project project) {
        HttpHandler handler = exchange -> {
            if (isInternalSelfUpdatePath(exchange.getRequestPath())) {
                exchange.setStatusCode(404); exchange.endExchange(); return;
            }
            Route selected;
            synchronized (project.routeLock) {
                String peer = exchange.getSourceAddress().getAddress().getHostAddress();
                boolean trusted = project.state.trustedProxyAddresses.contains(peer);
                for (var header : new ArrayList<>(exchange.getRequestHeaders().getHeaderNames())) {
                    String name = header.toString().toLowerCase(Locale.ROOT);
                    if (name.equals("forwarded") || (!trusted && name.startsWith("x-forwarded-")))
                        exchange.getRequestHeaders().remove(header);
                }
                selected = project.route;
                if (selected != null) selected.inFlight.incrementAndGet();
            }
            if (selected == null) { exchange.setStatusCode(503); exchange.getResponseSender().send("Application is not running"); return; }
            Route pinned = selected;
            exchange.addExchangeCompleteListener((completed, next) -> {
                pinned.inFlight.decrementAndGet(); next.proceed();
            });
            selected.handler.handleRequest(exchange);
        };
        project.server = Undertow.builder().setWorker(worker).setByteBufferPool(buffers)
                .addHttpListener(project.state.entryPort, "0.0.0.0", handler).build();
        project.server.start();
    }

    static boolean isInternalSelfUpdatePath(String rawPath) {
        if (rawPath == null) return false;
        int query = rawPath.indexOf('?');
        String path = query >= 0 ? rawPath.substring(0, query) : rawPath;
        int fragment = path.indexOf('#');
        if (fragment >= 0) path = path.substring(0, fragment);
        Deque<String> segments = new ArrayDeque<>();
        for (String part : path.split("/")) {
            int semi = part.indexOf(';');
            String clean = (semi >= 0 ? part.substring(0, semi) : part).trim();
            if (clean.isEmpty() || ".".equals(clean)) continue;
            if ("..".equals(clean)) {
                if (!segments.isEmpty()) segments.removeLast();
                continue;
            }
            segments.addLast(clean.toLowerCase(Locale.ROOT));
        }
        String normalized = "/" + String.join("/", segments);
        return normalized.equals("/internal/self-update") || normalized.startsWith("/internal/self-update/");
    }

    private Status status(String key) {
        Project project = projects.get(validId(key));
        if (project == null) return new Status(key, null, null, null, null, 0, false, null, "NOT_INSTALLED", false, "Project has not been deployed");
        synchronized (project.routeLock) {
            Instance active = project.state.active;
            boolean running = active != null && ("STATIC".equals(active.kind) || alive(active));
            return new Status(key, active == null ? null : active.buildId, active == null || active.pid == 0 ? null : active.pid,
                    active == null ? null : active.artifactPath, active == null ? null : active.logPath,
                    project.state.entryPort, running, project.state.deploymentId, project.state.phase,
                    !project.state.retired.isEmpty(), !project.state.retired.isEmpty() ? "Previous instance pending safe cleanup" : (running ? "Serving traffic" : "Application is not running"));
        }
    }

    private Status stop(Request request) throws Exception {
        Project project = projects.get(validId(request.projectKey));
        if (project == null) return status(request.projectKey);
        synchronized (project) {
            if (project.busy) throw new IllegalStateException("Deployment in progress");
            project.busy = true;
        }
        try {
            Route old;
            synchronized (project.routeLock) {
                old = project.route;
                if (old != null) {
                    project.state.retired.add(old.instance); project.retiredRoutes.put(old.instance, old);
                    project.state.active = null; project.state.phase = "STOPPING"; persist(project); project.route = null;
                }
            }
            if (old != null) {
                if (old.instance.handoverSecret != null) {
                    consoleCommand(old.instance, "pause");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, request.drainTimeoutSeconds));
                    while (System.nanoTime() < deadline
                            && (old.inFlight.get() != 0 || (alive(old.instance) && !consoleCommand(old.instance, "idle")))) {
                        Thread.sleep(50);
                    }
                } else {
                    waitDrained(old, Math.max(1, request.drainTimeoutSeconds));
                }
            }
            // Explicit stop also authorizes recovery of identities left uncertain by a daemon restart.
            List<Instance> retiredSnapshot;
            synchronized (project.routeLock) {
                for (Instance retired : project.state.retired) retired.uncertain = false;
                retiredSnapshot = List.copyOf(project.state.retired);
            }
            for (Instance retired : retiredSnapshot) {
                if (retired.handoverSecret != null && alive(retired)) consoleCommand(retired, "pause");
            }
            cleanupRetired(project, request.stopTimeoutSeconds);
            synchronized (project.routeLock) {
                project.state.phase = project.state.retired.isEmpty() ? "STOPPED" : "PENDING_CLEANUP"; persist(project);
            }
            return status(request.projectKey);
        } finally { synchronized (project) { project.busy = false; } }
    }

    private void cleanupRetired(Project project, int timeout) throws Exception {
        List<Instance> retired;
        synchronized (project.routeLock) { retired = List.copyOf(project.state.retired); }
        for (Instance instance : retired) {
            Route route;
            synchronized (project.routeLock) {
                route = project.retiredRoutes.get(instance);
                if (project.route != null && sameInstance(project.route.instance, instance)) continue;
            }
            if (instance.uncertain && alive(instance)) continue;
            if (route != null && route.inFlight.get() != 0) continue;
            if (instance.handoverSecret != null && alive(instance) && !consoleCommand(instance, "idle")) continue;
            if (!"JAVA".equals(instance.kind) || stopInstance(instance, Math.max(1, timeout))) {
                synchronized (project.routeLock) {
                    project.state.retired.remove(instance); project.retiredRoutes.remove(instance); persist(project);
                    if (route != null) route.close.run();
                }
            }
        }
        synchronized (project.routeLock) { persist(project); }
    }

    private static boolean sameInstance(Instance first, Instance second) {
        return first == second || (first.pid > 0 && first.pid == second.pid && first.startedAt == second.startedAt);
    }

    private boolean stopInstance(Instance instance, int seconds) throws Exception {
        if (!ProcessHandle.of(instance.pid).map(ProcessHandle::isAlive).orElse(false)) return true;
        if (!alive(instance)) throw new IllegalStateException("Refusing to signal PID with changed process identity: " + instance.pid);
        ProcessHandle handle = ProcessHandle.of(instance.pid).orElseThrow();
        handle.destroy();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (handle.isAlive() && System.nanoTime() < deadline) Thread.sleep(50);
        return !handle.isAlive();
    }

    private static boolean alive(Instance instance) {
        if (instance.pid <= 0) return false;
        return ProcessHandle.of(instance.pid).filter(ProcessHandle::isAlive).map(handle -> {
            var info = handle.info();
            if (info.startInstant().isEmpty() || info.startInstant().get().toEpochMilli() != instance.startedAt) return false;
            String[] args = info.arguments().orElse(new String[0]);
            for (int i = 0; i + 1 < args.length; i++)
                if ("-jar".equals(args[i]) && instance.artifactPath.equals(args[i + 1])) return true;
            return false;
        }).orElse(false);
    }

    private void waitReady(Instance instance, Request request) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(request.startupTimeoutSeconds);
        int consecutive = 0;
        do {
            if (!alive(instance)) throw new IOException("Candidate exited before readiness; inspect " + instance.logPath);
            consecutive = healthy(instance, request.readinessPath) ? consecutive + 1 : 0;
            if (consecutive >= 3) return;
            Thread.sleep(300);
        } while (System.nanoTime() < deadline);
        throw new IOException("Readiness check timed out; inspect " + instance.logPath);
    }

    private boolean consoleCommand(Instance instance, String action) {
        if (instance.handoverSecret == null || !alive(instance)) return false;
        try {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + instance.port
                    + "/internal/self-update/" + action)).header("X-Handover-Secret", instance.handoverSecret)
                    .timeout(Duration.ofSeconds(3)).POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (Exception failure) { return false; }
    }

    private boolean healthy(Instance instance, String path) {
        try {
            if (!alive(instance)) return false;
            var response = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + instance.port + path))
                    .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (Exception failure) { return false; }
    }
    private void observe(Instance instance, Request request) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(request.observationSeconds);
        while (System.nanoTime() < deadline) {
            if (!healthy(instance, request.readinessPath)) throw new IOException("Candidate became unhealthy after cutover");
            Thread.sleep(300);
        }
    }
    private static void waitDrained(Route route, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (route.inFlight.get() != 0 && System.nanoTime() < deadline) Thread.sleep(25);
    }

    private Path archive(Request request) throws IOException {
        Path incoming = Path.of(request.artifactPath).toAbsolutePath().normalize();
        if (!Files.isRegularFile(incoming) || !JsonStore.sha256(incoming).equalsIgnoreCase(request.artifactSha256))
            throw new IOException("Artifact SHA-256 verification failed");
        Path release = JsonStore.confined(Path.of(request.deployDir).resolve("releases"), request.buildId);
        Files.createDirectories(release);
        Path artifact = release.resolve("JAVA".equals(request.kind) ? "app.jar" : "dist.zip");
        if (Files.exists(artifact)) {
            if (!JsonStore.sha256(artifact).equalsIgnoreCase(request.artifactSha256)) throw new IOException("Immutable release already contains different bytes");
            return artifact;
        }
        Path temp = Files.createTempFile(release, ".artifact-", ".tmp");
        try {
            Files.copy(incoming, temp, StandardCopyOption.REPLACE_EXISTING);
            if (!JsonStore.sha256(temp).equalsIgnoreCase(request.artifactSha256)) throw new IOException("Artifact changed during copy");
            Files.move(temp, artifact, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temp); }
        return artifact;
    }

    static List<String> command(Request request, Instance instance, Path artifact) {
        List<String> result = new ArrayList<>(); result.add(request.javaBin);
        for (String arg : request.jvmArgs) {
            if (arg.startsWith("-D")) {
                String property = arg.substring(2).split("=", 2)[0];
                if (MANAGED_PROPERTIES.contains(property)) continue;
            }
            result.add(arg);
        }
        result.add("-jar"); result.add(artifact.toString());
        for (int i = 0; i < request.appArgs.size(); i++) {
            String arg = request.appArgs.get(i);
            String property = arg.startsWith("--") ? arg.substring(2).split("=", 2)[0] : "";
            if (MANAGED_PROPERTIES.contains(property) || property.equals("quick-deploy.handover-secret")) {
                if (!arg.contains("=") && i + 1 < request.appArgs.size()
                        && !request.appArgs.get(i + 1).startsWith("--")) i++;
                continue;
            }
            result.add(arg);
        }
        result.add("--server.port=" + instance.port); result.add("--server.address=127.0.0.1");
        result.add("--server.ssl.enabled=false"); result.add("--server.forward-headers-strategy=framework");
        result.add("--server.shutdown=graceful"); result.add("--spring.lifecycle.timeout-per-shutdown-phase=" + request.stopTimeoutSeconds + "s");
        return result;
    }

    private synchronized void ensurePortAvailable(Project current) {
        for (Project existing : projects.values()) if (existing.state.entryPort == current.state.entryPort)
            throw new IllegalArgumentException("Entry port already belongs to " + existing.state.projectKey);
    }
    private static int availablePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) { return socket.getLocalPort(); }
    }
    private void persist(Project project) throws IOException { JsonStore.write(home.resolve("projects").resolve(project.state.projectKey + ".json"), project.state); }
    private void writeJob(Deployment job) throws IOException {
        job.updatedAt = System.currentTimeMillis(); JsonStore.write(home.resolve("deployments").resolve(job.deploymentId + ".json"), job);
    }
    private void phase(Project project, Deployment job, String phase, String message) throws IOException {
        synchronized (job) { job.phase = phase; job.message = message; writeJob(job); }
        synchronized (project.routeLock) { project.state.phase = phase; persist(project); }
    }
    private void complete(Project project, Deployment job, String phase, boolean success, String message) throws IOException {
        phase(project, job, phase, message);
        synchronized (job) { job.success = success; writeJob(job); }
    }
    private static Deployment snapshot(Deployment deployment) {
        synchronized (deployment) { return JsonStore.JSON.convertValue(deployment, Deployment.class); }
    }
    private void validate(Request request) throws IOException {
        validId(request.projectKey); validId(request.deploymentId); validId(request.buildId);
        if (request.consoleSelfUpdate && (!"JAVA".equals(request.kind) || !"/internal/self-update/ready".equals(request.readinessPath)))
            throw new IllegalArgumentException("Console self-update requires JAVA and /internal/self-update/ready");
        if (!Set.of("JAVA", "STATIC").contains(request.kind)) throw new IllegalArgumentException("kind must be JAVA or STATIC");
        if (request.entryPort < 1 || request.entryPort > 65535) throw new IllegalArgumentException("entryPort must be 1..65535");
        Path dir = Path.of(Objects.requireNonNull(request.deployDir)).toAbsolutePath().normalize();
        if (!Path.of(request.deployDir).isAbsolute() || dir.getNameCount() < 2) throw new IllegalArgumentException("deployDir must be an application-specific absolute directory");
        Files.createDirectories(dir); request.deployDir = dir.toRealPath().toString();
        if (request.artifactSha256 == null || !request.artifactSha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("artifactSha256 is required");
        if (request.artifactPath == null || !Path.of(request.artifactPath).isAbsolute()) throw new IllegalArgumentException("Absolute artifactPath is required");
        if ("JAVA".equals(request.kind) && (request.readinessPath == null || !request.readinessPath.startsWith("/")
                || request.readinessPath.startsWith("//") || request.readinessPath.contains("#"))) throw new IllegalArgumentException("readinessPath must be a local HTTP path");
        if (request.javaBin == null || request.jvmArgs == null || request.appArgs == null) throw new IllegalArgumentException("Invalid launch arguments");
        if (request.trustedProxyAddresses == null) request.trustedProxyAddresses = List.of();
        List<String> trusted = new ArrayList<>();
        for (String address : request.trustedProxyAddresses) {
            if (address == null || !(address.matches("[0-9]{1,3}([.][0-9]{1,3}){3}")
                    || (address.contains(":") && address.matches("[0-9A-Fa-f:.]+"))))
                throw new IllegalArgumentException("Trusted proxies must be literal IP addresses");
            trusted.add(InetAddress.getByName(address).getHostAddress());
        }
        request.trustedProxyAddresses = List.copyOf(trusted);
        if (request.startupTimeoutSeconds < 1 || request.startupTimeoutSeconds > 3600 || request.observationSeconds < 0
                || request.observationSeconds > 300 || request.drainTimeoutSeconds < 1 || request.drainTimeoutSeconds > 3600
                || request.stopTimeoutSeconds < 1 || request.stopTimeoutSeconds > 300) throw new IllegalArgumentException("Invalid lifecycle timeout");
    }
    private static String validId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,120}")) throw new IllegalArgumentException("Invalid identifier"); return id;
    }

    private void restore() throws IOException {
        try (var stream = Files.list(home.resolve("deployments"))) {
            for (Path file : stream.filter(p -> p.toString().endsWith(".json")).toList()) {
                Deployment job = JsonStore.JSON.readValue(file.toFile(), Deployment.class); validId(job.deploymentId);
                if (!job.terminal) { job.terminal = true; job.success = false; job.phase = "INTERRUPTED";
                    job.message = "Plugin restarted; inspect current project status before retrying"; writeJob(job); }
                deployments.put(job.deploymentId, job);
            }
        }
        try (var stream = Files.list(home.resolve("projects"))) {
            for (Path file : stream.filter(p -> p.toString().endsWith(".json")).toList()) {
                ProjectState state = JsonStore.JSON.readValue(file.toFile(), ProjectState.class); validId(state.projectKey);
                Project project = new Project(state);
                if (state.candidate != null) { state.candidate.uncertain = true; state.retired.add(state.candidate); state.candidate = null; }
                for (Instance retired : state.retired) retired.uncertain = true;
                if (state.active != null && ("STATIC".equals(state.active.kind) || alive(state.active))) project.route = route(state.active);
                else if (state.active != null) state.phase = "FAILED";
                if (state.deploymentId != null) {
                    Deployment job = deployments.get(state.deploymentId);
                    if (job != null && "INTERRUPTED".equals(job.phase)) state.phase = "INTERRUPTED";
                }
                state.consoleSelfUpdate = state.consoleSelfUpdate || (state.active != null && state.active.handoverSecret != null);
                ensurePortAvailable(project); startListener(project); projects.put(state.projectKey, project); persist(project);
                if (state.active != null && state.active.handoverSecret != null && alive(state.active)) {
                    project.busy = true;
                    executor.submit(() -> {
                        try {
                            List<Instance> retiredSnapshot;
                            synchronized (project.routeLock) { retiredSnapshot = List.copyOf(state.retired); }
                            while (!closing && alive(state.active)) {
                                boolean waiting = false;
                                for (Instance retired : retiredSnapshot) {
                                    if (alive(retired) && !consoleCommand(retired, "idle")) {
                                        consoleCommand(retired, "pause");
                                        waiting = true;
                                    }
                                }
                                if (!waiting) break;
                                Thread.sleep(100);
                            }
                            if (!closing && alive(state.active) && consoleCommand(state.active, "activate")) {
                                synchronized (project.routeLock) { for (Instance retired : state.retired) retired.uncertain = false; }
                                cleanupRetired(project, 15);
                            }
                        } catch (Exception failure) { System.err.println("Console recovery requires inspection: " + failure.getMessage()); }
                        finally { synchronized (project) { project.busy = false; } }
                    });
                }
            }
        }
    }

    @Override public synchronized void close() {
        if (closing) return;
        closing = true; executor.shutdownNow();
        for (Project project : projects.values()) {
            if (project.server != null) project.server.stop();
            synchronized (project.routeLock) {
                if (project.route != null) project.route.close.run();
                for (Route route : project.retiredRoutes.values()) route.close.run();
            }
        }
        worker.shutdownNow(); buffers.close();
    }
}
