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
            if ("resolve-plugin-home".equals(arguments[0])) { resolvePluginHome(options); return; }
            Path home = Path.of(required(options, "--home")).toAbsolutePath().normalize();
            if ("daemon".equals(arguments[0])) daemon(home);
            else if ("bootstrap-console".equals(arguments[0])) bootstrapConsole(home, options);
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
        var response = exchange(home, request);
        System.out.println(response);
        if (!response.path("ok").asBoolean()) System.exit(2);
    }

    private static com.fasterxml.jackson.databind.JsonNode exchange(Path home, Request request) throws Exception {
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.connect(UnixDomainSocketAddress.of(socket(home)));
            OutputStream output = Channels.newOutputStream(channel);
            output.write(JsonStore.JSON.writeValueAsBytes(request)); output.write('\n'); output.flush();
            String response = readLine(Channels.newInputStream(channel));
            var tree = JsonStore.JSON.readTree(response);
            return tree;
        }
    }

    private static void bootstrapConsole(Path home, Map<String, String> options) throws Exception {
        Path configFile = Path.of(required(options, "--request"));
        if (Files.size(configFile) > MAX_REQUEST) throw new IllegalArgumentException("Project configuration too large");
        var config = JsonStore.JSON.readTree(configFile.toFile());
        var nodes = config.path("remoteServers");
        String projectId = config.path("projectId").asText("");
        if (projectId.isBlank()) throw new IllegalArgumentException("projectId is required");
        if ("STATIC".equals(config.path("buildTool").asText("MAVEN")))
            throw new IllegalArgumentException("Console self-update cannot use STATIC buildTool");
        if (!config.path("consoleSelfUpdate").asBoolean() || !"REMOTE_PLUGIN".equals(config.path("deploymentMode").asText())
                || nodes.size() != 1 || !"LOCAL".equals(nodes.get(0).path("nodeType").asText()))
            throw new IllegalArgumentException("Bootstrap requires consoleSelfUpdate=true, REMOTE_PLUGIN and one LOCAL node");
        var node = nodes.get(0);
        String rawDir = node.path("remoteDeployDir").asText("");
        if (rawDir.isBlank() || !rawDir.startsWith("/"))
            throw new IllegalArgumentException("remoteDeployDir must be an absolute path");
        Path dir = Path.of(rawDir).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        Path jar = Path.of(required(options, "--jar")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) throw new IllegalArgumentException("Console JAR not found: " + jar);
        Request request = new Request();
        request.action = "deploy";
        String suffix = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(dir.toString().getBytes(StandardCharsets.UTF_8))).substring(0, 12);
        request.projectKey = projectId + "_" + suffix;
        request.deploymentId = "bootstrap_" + UUID.randomUUID().toString().replace("-", "");
        request.buildId = request.deploymentId;
        request.artifactPath = jar.toString(); request.artifactSha256 = JsonStore.sha256(jar);
        request.deployDir = dir.toString(); request.kind = "JAVA"; request.consoleSelfUpdate = true;
        request.entryPort = node.path("entryPort").asInt();
        String rawJava = node.path("remoteJavaBin").asText("");
        request.javaBin = rawJava.isBlank() ? "java" : rawJava;
        var jvmOptsNode = config.get("jvmOpts");
        String jvmOpts = (jvmOptsNode == null || jvmOptsNode.isNull()) ? "-Xmx512m" : jvmOptsNode.asText();
        request.jvmArgs = splitArgs(jvmOpts);
        request.appArgs = splitArgs(config.path("appArgs").asText(""));
        if (node.path("trustedProxyAddresses").isArray()) {
            for (var addr : node.path("trustedProxyAddresses")) {
                if (!addr.asText("").isBlank()) request.trustedProxyAddresses.add(addr.asText().trim());
            }
        }
        String rawAppHome = extractOptionValue(request.appArgs, "quick-deploy.remote-plugin-home");
        boolean explicitInAppArgs = rawAppHome != null && !rawAppHome.isBlank();
        if (explicitInAppArgs) {
            Path configuredHome = validatePluginHome(rawAppHome);
            if (!configuredHome.equals(home)) {
                throw new IllegalArgumentException("Plugin daemon --home (" + home
                        + ") does not match appArgs --quick-deploy.remote-plugin-home (" + configuredHome + ")");
            }
        }
        stripOption(request.appArgs, "quick-deploy.remote-plugin-home");
        Path defaultHome = Path.of(System.getProperty("user.home", ""), ".quick-deploy", "remote-plugin").toAbsolutePath().normalize();
        if (explicitInAppArgs || !home.equals(defaultHome)) {
            request.appArgs.add("--quick-deploy.remote-plugin-home=" + home);
        }
        request.readinessPath = "/internal/self-update/ready";
        var submitted = exchange(home, request);
        if (!submitted.path("ok").asBoolean()) throw new IOException(submitted.path("error").asText());
        Request query = new Request(); query.action = "deployment"; query.projectKey = request.projectKey; query.deploymentId = request.deploymentId;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
        while (System.nanoTime() < deadline) {
            var response = exchange(home, query);
            if (!response.path("ok").asBoolean()) throw new IOException(response.path("error").asText());
            if (response.path("data").path("terminal").asBoolean()) {
                System.out.println(response);
                if (!response.path("data").path("success").asBoolean()) {
                    throw new IOException("Console bootstrap failed (" + response.path("data").path("phase").asText("")
                            + "): " + response.path("data").path("message").asText(""));
                }
                return;
            }
            Thread.sleep(300);
        }
        throw new IOException("Bootstrap continues remotely; deploymentId=" + request.deploymentId);
    }

    private static void resolvePluginHome(Map<String, String> options) throws Exception {
        Path configFile = Path.of(required(options, "--request"));
        if (Files.size(configFile) > MAX_REQUEST) throw new IllegalArgumentException("Project configuration too large");
        var config = JsonStore.JSON.readTree(configFile.toFile());
        String rawHome = extractOptionValue(splitArgs(config.path("appArgs").asText("")), "quick-deploy.remote-plugin-home");
        if (rawHome != null && !rawHome.isBlank()) {
            Path normalized = validatePluginHome(rawHome);
            socket(normalized);
            System.out.println(normalized);
        }
    }

    private static Path validatePluginHome(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.startsWith("/") || trimmed.contains("\n") || trimmed.contains("/../") || trimmed.endsWith("/..")) {
            throw new IllegalArgumentException("quick-deploy.remote-plugin-home must be an absolute dedicated directory");
        }
        return Path.of(trimmed).toAbsolutePath().normalize();
    }

    static String extractOptionValue(List<String> args, String optionName) {
        String prefix = "--" + optionName;
        String value = null;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals(prefix)) {
                if (i + 1 < args.size() && !args.get(i + 1).startsWith("--")) {
                    value = args.get(++i);
                }
            } else if (arg.startsWith(prefix + "=")) {
                value = arg.substring(prefix.length() + 1);
            }
        }
        return value;
    }

    static void stripOption(List<String> args, String optionName) {
        String prefix = "--" + optionName;
        for (int i = 0; i < args.size();) {
            String arg = args.get(i);
            if (arg.equals(prefix)) {
                args.remove(i);
                if (i < args.size() && !args.get(i).startsWith("--")) {
                    args.remove(i);
                }
            } else if (arg.startsWith(prefix + "=")) {
                args.remove(i);
            } else {
                i++;
            }
        }
    }

    private static List<String> splitArgs(String value) {
        List<String> args = new ArrayList<>();
        var matcher = java.util.regex.Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)").matcher(value);
        while (matcher.find()) args.add(matcher.group(1) != null ? matcher.group(1) : matcher.group(2) != null ? matcher.group(2) : matcher.group(3));
        return args;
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
