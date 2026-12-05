package com.example.quickdeploy.plugin;

import com.example.quickdeploy.plugin.Protocol.Request;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;

/** A local-only control plane; remote callers authenticate through SSH. */
public final class PluginMain {
    private static final int MAX_REQUEST = 1024 * 1024;
    private PluginMain() {}

    public static void main(String[] arguments) {
        try {
            if (arguments.length == 0) throw new IllegalArgumentException("Usage: daemon --home PATH | ctl --home PATH --request JSON_FILE");
            Map<String, String> options = options(arguments);
            Path home = Path.of(required(options, "--home")).toAbsolutePath().normalize();
            if ("daemon".equals(arguments[0])) daemon(home);
            else if ("ctl".equals(arguments[0])) control(home, Path.of(required(options, "--request")));
            else throw new IllegalArgumentException("Unknown command: " + arguments[0]);
        } catch (Exception failure) {
            try { System.out.println(JsonStore.JSON.writeValueAsString(Map.of("ok", false, "error", Objects.toString(failure.getMessage(), failure.getClass().getSimpleName())))); }
            catch (Exception ignored) { System.out.println("{\"ok\":false,\"error\":\"Plugin command failed\"}"); }
            System.exit(1);
        }
    }

    private static void daemon(Path home) throws Exception {
        JsonStore.privateDirectory(home);
        Path socket = socket(home);
        try (FileChannel file = FileChannel.open(home.resolve("daemon.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = file.tryLock();
            if (lock == null) throw new IllegalStateException("Plugin daemon is already running");
            try (lock; DeploymentEngine engine = new DeploymentEngine(home);
                 ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                Files.deleteIfExists(socket);
                server.bind(UnixDomainSocketAddress.of(socket));
                Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
                JsonStore.write(home.resolve("daemon.json"), Map.of("pid", ProcessHandle.current().pid(), "version", "1.0.0"));
                ExecutorService clients = Executors.newFixedThreadPool(4, r -> { Thread thread = new Thread(r, "qd-control"); thread.setDaemon(true); return thread; });
                Thread hook = new Thread(() -> {
                    try { server.close(); } catch (IOException ignored) { }
                    engine.close(); clients.shutdownNow();
                }, "qd-plugin-shutdown");
                Runtime.getRuntime().addShutdownHook(hook);
                try {
                    while (server.isOpen()) {
                        SocketChannel channel = server.accept();
                        clients.execute(() -> serve(channel, engine));
                    }
                } finally {
                    clients.shutdownNow();
                    try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) { }
                    Files.deleteIfExists(socket);
                }
            }
        }
    }

    private static void serve(SocketChannel channel, DeploymentEngine engine) {
        try (channel) {
            Object response;
            try {
                Request request = JsonStore.JSON.readValue(readLine(Channels.newInputStream(channel)), Request.class);
                response = Map.of("ok", true, "data", engine.handle(request));
            } catch (Exception failure) {
                response = Map.of("ok", false, "error", Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()));
            }
            byte[] bytes = (JsonStore.JSON.writeValueAsString(response) + "\n").getBytes(StandardCharsets.UTF_8);
            OutputStream output = Channels.newOutputStream(channel); output.write(bytes); output.flush();
        } catch (IOException ignored) { /* A disconnected SSH client must not cancel a deployment. */ }
    }

    private static void control(Path home, Path requestFile) throws Exception {
        if (Files.size(requestFile) > MAX_REQUEST) throw new IllegalArgumentException("Request is too large");
        Request request = JsonStore.JSON.readValue(requestFile.toFile(), Request.class);
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(socket(home)));
            OutputStream output = Channels.newOutputStream(channel);
            output.write(JsonStore.JSON.writeValueAsBytes(request)); output.write('\n'); output.flush();
            String response = readLine(Channels.newInputStream(channel));
            var tree = JsonStore.JSON.readTree(response);
            System.out.println(response);
            if (!tree.path("ok").asBoolean()) System.exit(2);
        }
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int next;
        while ((next = input.read()) != -1 && next != '\n') {
            if (bytes.size() >= MAX_REQUEST) throw new IOException("Control message too large");
            bytes.write(next);
        }
        if (bytes.size() == 0) throw new EOFException("Plugin closed the control connection");
        return bytes.toString(StandardCharsets.UTF_8);
    }
    private static Path socket(Path home) {
        Path socket = home.resolve("control.sock");
        if (socket.toString().getBytes(StandardCharsets.UTF_8).length > 100)
            throw new IllegalArgumentException("Plugin home path is too long for a Unix socket (maximum 87 bytes)");
        return socket;
    }
    private static Map<String, String> options(String[] arguments) {
        if (arguments.length % 2 != 1) throw new IllegalArgumentException("Each option requires a value");
        Map<String, String> result = new HashMap<>();
        for (int i = 1; i + 1 < arguments.length; i += 2) {
            if (result.put(arguments[i], arguments[i + 1]) != null) throw new IllegalArgumentException("Duplicate option: " + arguments[i]);
        }
        return result;
    }
    private static String required(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is required");
        return value;
    }
}
