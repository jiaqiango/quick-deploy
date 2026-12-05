package com.example.quickdeploy.plugin;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** A real HTTP child process; tests package this class into an executable JAR. */
public final class FixtureApplication {
    private static final Object HANDOVER_LOCK = new Object();
    private static String role = "ACTIVE";
    private static int inFlightRequests = 0;
    private static int backgroundTasks = 0;

    public static void main(String[] args) throws Exception {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            int separator = arg.indexOf('=');
            if (separator > 0) options.put(arg.substring(0, separator), arg.substring(separator + 1));
        }
        Thread.sleep(Long.parseLong(options.getOrDefault("--startup-delay-ms", "0")));
        String label = options.getOrDefault("--label", "one");
        String secret = System.getenv("QUICK_DEPLOY_HANDOVER_SECRET");
        boolean managedConsole = secret != null && !secret.isBlank();
        synchronized (HANDOVER_LOCK) {
            role = managedConsole ? "WARMING" : "ACTIVE";
        }

        HttpServer server = HttpServer.create(new InetSocketAddress(options.getOrDefault("--server.address", "127.0.0.1"),
                Integer.parseInt(options.get("--server.port"))), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        java.util.concurrent.atomic.AtomicInteger healthChecks = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();

            if (path.equals("/internal/self-update/ready")) {
                boolean fail = options.containsKey("--fail-health")
                        || (options.containsKey("--fail-after-health-count") && healthChecks.incrementAndGet()
                        > Integer.parseInt(options.get("--fail-after-health-count")));
                boolean aborted;
                synchronized (HANDOVER_LOCK) { aborted = "ABORTED".equals(role); }
                send(exchange, (fail || aborted) ? 503 : 200, label, "quick-deploy");
                return;
            }
            if (path.startsWith("/internal/self-update/")) {
                String provided = exchange.getRequestHeaders().getFirst("X-Handover-Secret");
                if (!managedConsole || !secret.equals(provided)) {
                    send(exchange, 403, label, "Forbidden");
                    return;
                }
                String action = path.substring("/internal/self-update/".length());
                switch (action) {
                    case "pause" -> {
                        synchronized (HANDOVER_LOCK) {
                            role = "WARMING".equals(role) ? "ABORTED" : "RETIRING";
                            HANDOVER_LOCK.notifyAll();
                        }
                        send(exchange, 200, label, "paused");
                    }
                    case "activate" -> {
                        if (options.containsKey("--fail-activate")) {
                            send(exchange, 500, label, "activate failed");
                            return;
                        }
                        boolean ok;
                        synchronized (HANDOVER_LOCK) {
                            ok = !"ABORTED".equals(role);
                            if (ok) {
                                role = "ACTIVE";
                                HANDOVER_LOCK.notifyAll();
                            }
                        }
                        if (ok && options.containsKey("--activated-file")) {
                            Files.writeString(Path.of(options.get("--activated-file")),
                                    label + ":" + System.nanoTime());
                        }
                        send(exchange, ok ? 200 : 409, label, ok ? "active" : "aborted");
                    }
                    case "idle" -> {
                        boolean isIdle;
                        synchronized (HANDOVER_LOCK) {
                            isIdle = !"ACTIVE".equals(role) && backgroundTasks == 0 && inFlightRequests == 0;
                        }
                        send(exchange, isIdle ? 200 : 409, label, isIdle ? "idle" : "busy");
                    }
                    default -> send(exchange, 404, label, "not found");
                }
                return;
            }

            boolean api = managedConsole && path.startsWith("/api/");
            if (api) {
                synchronized (HANDOVER_LOCK) {
                    while ("WARMING".equals(role)) {
                        try { HANDOVER_LOCK.wait(); }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            send(exchange, 503, label, "interrupted");
                            return;
                        }
                    }
                    if ("ABORTED".equals(role)) {
                        send(exchange, 503, label, "Console is shutting down");
                        return;
                    }
                    inFlightRequests++;
                }
            }
            try {
                if (path.equals("/api/bg")) {
                    long ms = 500;
                    if (query != null && query.startsWith("ms=")) {
                        ms = Long.parseLong(query.substring(3));
                    }
                    synchronized (HANDOVER_LOCK) { backgroundTasks++; }
                    long duration = ms;
                    Thread bg = new Thread(() -> {
                        try {
                            Thread.sleep(duration);
                            if (options.containsKey("--bg-done-file")) {
                                Files.writeString(Path.of(options.get("--bg-done-file")),
                                        label + ":" + System.nanoTime());
                            }
                        } catch (Exception ignored) {
                        } finally {
                            synchronized (HANDOVER_LOCK) {
                                backgroundTasks--;
                                HANDOVER_LOCK.notifyAll();
                            }
                        }
                    });
                    bg.setDaemon(true);
                    bg.start();
                    send(exchange, 200, label, label + ":bg-started");
                    return;
                }
                if (path.equals("/slow")) {
                    String signal = options.get("--signal");
                    if (signal != null) Files.writeString(Path.of(signal), "entered");
                    try { Thread.sleep(Long.parseLong(options.getOrDefault("--slow-ms", "6000"))); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                String body = path.equals("/forwarded")
                        ? String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"))
                        : path.equals("/echo")
                        ? label + ":" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                        : label;
                int code = path.equals("/health") && (options.containsKey("--fail-health")
                        || (options.containsKey("--fail-after-health-count") && healthChecks.incrementAndGet()
                        > Integer.parseInt(options.get("--fail-after-health-count")))) ? 503 : 200;
                send(exchange, code, label, body);
            } finally {
                if (api) {
                    synchronized (HANDOVER_LOCK) {
                        inFlightRequests--;
                        HANDOVER_LOCK.notifyAll();
                    }
                }
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        server.start();
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int code, String label, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("X-App-Version", label);
        exchange.sendResponseHeaders(code, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
