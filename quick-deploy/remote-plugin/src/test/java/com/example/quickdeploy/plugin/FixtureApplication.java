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
    public static void main(String[] args) throws Exception {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            int separator = arg.indexOf('=');
            if (separator > 0) options.put(arg.substring(0, separator), arg.substring(separator + 1));
        }
        Thread.sleep(Long.parseLong(options.getOrDefault("--startup-delay-ms", "0")));
        String label = options.getOrDefault("--label", "one");
        HttpServer server = HttpServer.create(new InetSocketAddress(options.getOrDefault("--server.address", "127.0.0.1"),
                Integer.parseInt(options.get("--server.port"))), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        java.util.concurrent.atomic.AtomicInteger healthChecks = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/slow")) {
                String signal = options.get("--signal");
                if (signal != null) Files.writeString(Path.of(signal), "entered");
                try { Thread.sleep(Long.parseLong(options.getOrDefault("--slow-ms", "6000"))); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            byte[] bytes = (path.equals("/forwarded")
                    ? String.valueOf(exchange.getRequestHeaders().getFirst("X-Forwarded-Proto"))
                    : path.equals("/echo")
                    ? label + ":" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
                    : label).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-App-Version", label);
            int code = path.equals("/health") && (options.containsKey("--fail-health")
                    || (options.containsKey("--fail-after-health-count") && healthChecks.incrementAndGet()
                    > Integer.parseInt(options.get("--fail-after-health-count")))) ? 503 : 200;
            exchange.sendResponseHeaders(code, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
        server.start();
    }
}
