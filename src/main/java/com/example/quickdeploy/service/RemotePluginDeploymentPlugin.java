package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.*;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;

/** Thin SSH/LOCAL adapter. The remote daemon owns release execution and survives this connection. */
public final class RemotePluginDeploymentPlugin implements DeploymentPlugin {
    private final WorkspaceRepository repository;
    private final DeployProperties properties;
    private final ObjectMapper json = JsonMapper.builder().findAndAddModules().build();

    public RemotePluginDeploymentPlugin(WorkspaceRepository repository, DeployProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    private NodeClient open(RemoteServerConfig server) {
        if (server.isLocal()) return new LocalNodeClient();
        return new SshNodeClient(SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs()),
                server, properties.getSshConnectTimeoutMs());
    }

    public Map<String, Object> install(RemoteServerConfig server) {
        Path artifact = Path.of(properties.getRemotePluginJar()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(artifact)) {
            throw new BusinessException(400, "Remote plugin JAR not found: " + artifact
                    + ". Build the distribution or set quick-deploy.remote-plugin-jar.");
        }
        try (NodeClient node = open(server)) {
            String home = home(node);
            var version = node.exec(q(javaBin(server)) + " -version", properties.getSshCommandTimeoutSeconds());
            var match = java.util.regex.Pattern.compile("version \\\"(\\d+)").matcher(version.combinedOutput());
            if (version.exitCode() != 0 || !match.find() || Integer.parseInt(match.group(1)) < 17) {
                throw new BusinessException(400, "Remote plugin requires Java 17+: " + version.combinedOutput());
            }
            String hash = ZipUtils.sha256Hex(artifact);
            String target = home + "/plugin-" + hash + ".jar";
            String current = currentJar(node, home);
            if (current != null && ping(node, server, home, current)) {
                if (!current.equals(target)) {
                    throw new BusinessException(409, "A different plugin version is running. Plugin upgrades require a maintenance window.");
                }
                return pluginInfo(server, home, true, true, "Plugin already installed and running");
            }
            // Install under an immutable filename. Never overwrite the JAR of a running daemon.
            String uploadName = "plugin-upload-" + UUID.randomUUID() + ".jar";
            node.upload(artifact, home, uploadName);
            String uploaded = home + "/" + uploadName;
            String script = "set -eu; umask 077; mkdir -p " + q(home) + "; chmod 700 " + q(home) + "; "
                    + "mkdir " + q(home + "/install.lock") + " || { echo 'Plugin installation already in progress'; exit 1; }; "
                    + "trap " + q("rmdir " + q(home + "/install.lock")) + " EXIT; "
                    + "qd_previous=''; if [ -f " + q(home + "/current.jar.path") + " ]; then qd_previous=$(cat "
                    + q(home + "/current.jar.path") + "); fi; test \"$qd_previous\" = " + q(current == null ? "" : current)
                    + " || { echo 'Plugin installation changed concurrently; retry installation'; exit 1; }; "
                    + "test \"$(sha256sum " + q(uploaded) + " | cut -d ' ' -f 1)\" = " + q(hash) + "; "
                    + "if [ -f " + q(target) + " ]; then rm -f " + q(uploaded) + "; else mv " + q(uploaded) + " " + q(target) + "; fi; "
                    + "printf '%s' " + q(target) + " > " + q(home + "/current.jar.path.tmp") + "; "
                    + "mv " + q(home + "/current.jar.path.tmp") + " " + q(home + "/current.jar.path") + "; "
                    + "cd " + q(home) + "; ( nohup " + q(javaBin(server)) + " -jar " + q(target)
                    + " daemon --home " + q(home) + " </dev/null >> " + q(home + "/daemon.log") + " 2>&1 & )";
            requireSuccess(node.exec(wrap(script), properties.getSshCommandTimeoutSeconds()), "Plugin installation failed");
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                if (ping(node, server, home, target)) {
                    return pluginInfo(server, home, true, true, "Plugin installed and running (requires Java 17+)");
                }
                pause(300);
            }
            throw new BusinessException(500, "Plugin did not become ready. Verify Java 17+ and inspect " + home + "/daemon.log");
        } catch (IOException e) {
            throw new BusinessException("Failed to read remote plugin JAR: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> pluginStatus(RemoteServerConfig server) {
        try (NodeClient node = open(server)) {
            String home = home(node);
            String jar = currentJar(node, home);
            boolean running = jar != null && ping(node, server, home, jar);
            return pluginInfo(server, home, jar != null, running,
                    running ? "Plugin running" : "Install/start the plugin before deploying");
        } catch (Exception e) {
            return pluginInfo(server, null, false, false, e.getMessage());
        }
    }

    @Override
    public NodeRuntimeStatus deploy(ProjectConfig project, RemoteServerConfig server, String buildId,
                                    Path artifact, String jvmOpts, String appArgs) {
        DeploymentRecord record = new DeploymentRecord();
        record.deploymentId = "d_" + UUID.randomUUID().toString().replace("-", "");
        record.projectId = project.getProjectId();
        record.serverId = server.getServerId();
        record.buildId = buildId;
        record.phase = "UPLOADING";
        record.startedAt = record.updatedAt = LocalDateTime.now();
        repository.saveDeployment(record);
        boolean submitAttempted = false;
        try (NodeClient node = open(server)) {
            String home = home(node);
            String jar = requireInstalled(node, server, home);
            var launchArgs = CommandUtils.parseSafeArgs(appArgs);
            if (project.isConsoleSelfUpdate()) {
                String requestedHome = extractSpringOption(launchArgs, "quick-deploy.remote-plugin-home");
                if (requestedHome != null && !requestedHome.isBlank()) {
                    String normalizedRequested = normalizeValidatedPluginHome(requestedHome);
                    if (!normalizedRequested.equals(home)) {
                        throw new BusinessException(400, "Cannot change quick-deploy.remote-plugin-home during online self-update (current plugin home: "
                                + home + ", requested: " + normalizedRequested
                                + "). Stop the old plugin in a maintenance window and re-run self-update/start-console.sh.");
                    }
                }
                launchArgs = buildConsoleLaunchArgs(launchArgs, properties);
            }
            String uploadDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir())
                    + "/.quickdeploy/uploads/" + record.deploymentId;
            String fileName = project.getBuildTool() == BuildTool.STATIC ? "dist.zip" : "application.jar";
            node.upload(artifact, uploadDir, fileName);
            Map<String, Object> request = command("deploy", project, server);
            request.put("deploymentId", record.deploymentId);
            request.put("buildId", buildId);
            request.put("artifactPath", uploadDir + "/" + fileName);
            request.put("artifactSha256", ZipUtils.sha256Hex(artifact));
            request.put("deployDir", SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir()));
            request.put("consoleSelfUpdate", project.isConsoleSelfUpdate());
            request.put("kind", project.getBuildTool() == BuildTool.STATIC ? "STATIC" : "JAVA");
            request.put("entryPort", server.getEntryPort());
            request.put("trustedProxyAddresses", server.getTrustedProxyAddresses());
            request.put("javaBin", server.getRemoteJavaBin());
            request.put("jvmArgs", CommandUtils.parseSafeArgs(jvmOpts));
            request.put("appArgs", launchArgs);
            request.put("readinessPath", project.isConsoleSelfUpdate() ? "/internal/self-update/ready" : project.getReadinessPath());
            request.put("startupTimeoutSeconds", properties.getPluginStartupTimeoutSeconds());
            request.put("observationSeconds", properties.getPluginObservationSeconds());
            request.put("drainTimeoutSeconds", properties.getPluginDrainTimeoutSeconds());
            request.put("stopTimeoutSeconds", properties.getStopTimeoutSeconds());
            submitAttempted = true;
            update(record, invoke(node, server, home, jar, request));
            if (project.isConsoleSelfUpdate()) {
                return new NodeRuntimeStatus(server.getServerId(), server.getHost(), server.getPort(),
                        AppStatus.STARTING, null, null, null, null, null, null,
                        "Self-update accepted; query deploymentId=" + record.deploymentId, LocalDateTime.now(),
                        record.deploymentId, record.phase, false, server.getEntryPort());
            }
            long seconds = properties.getPluginStartupTimeoutSeconds() + properties.getPluginObservationSeconds()
                    + properties.getPluginDrainTimeoutSeconds() + properties.getStopTimeoutSeconds() * 2 + 60;
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(Math.max(30, seconds));
            while (!record.terminal && System.nanoTime() < deadline) {
                pause(500);
                Map<String, Object> query = command("deployment", project, server);
                query.put("deploymentId", record.deploymentId);
                update(record, invoke(node, server, home, jar, query));
            }
            if (!record.terminal) {
                throw new BusinessException(504, "Deployment continues remotely; query deploymentId=" + record.deploymentId);
            }
            if (!record.success) throw new BusinessException(500,
                    "Deployment [" + record.deploymentId + "] " + record.phase + ": " + record.message);
            return status(node, server, project, home, jar);
        } catch (Exception e) {
            if (!record.terminal) {
                boolean uncertain = submitAttempted && !(e instanceof PluginRejectedException);
                record.phase = uncertain ? "UNKNOWN" : "FAILED";
                record.terminal = !uncertain;
                record.message = e.getMessage() + "; deploymentId=" + record.deploymentId
                        + (uncertain ? ". The daemon may still be executing; query this deployment before retrying." : "");
                record.updatedAt = LocalDateTime.now();
                repository.saveDeployment(record);
            }
            if (e instanceof BusinessException be) throw new BusinessException(be.getCode(),
                    be.getMessage() + " (deploymentId=" + record.deploymentId + ")", be);
            throw new BusinessException("Remote deployment failed (deploymentId=" + record.deploymentId + "): " + e.getMessage(), e);
        }
    }

    public NodeRuntimeStatus status(ProjectConfig project, RemoteServerConfig server) {
        try (NodeClient node = open(server)) {
            String home = home(node);
            return status(node, server, project, home, requireInstalled(node, server, home));
        }
    }

    private NodeRuntimeStatus status(NodeClient node, RemoteServerConfig server, ProjectConfig project,
                                     String home, String jar) {
        JsonNode data = invoke(node, server, home, jar, command("status", project, server));
        return new NodeRuntimeStatus(server.getServerId(), server.getHost(), server.getPort(),
                data.path("running").asBoolean() ? AppStatus.RUNNING : AppStatus.STOPPED,
                data.path("pid").isNumber() ? data.path("pid").asLong() : null,
                nullable(data, "buildId"), nullable(data, "artifactPath"), nullable(data, "logPath"),
                null, null, nullable(data, "message"), LocalDateTime.now(),
                nullable(data, "deploymentId"), nullable(data, "phase"), data.path("pendingCleanup").asBoolean(),
                data.path("entryPort").isInt() ? data.path("entryPort").asInt() : server.getEntryPort());
    }

    public NodeRuntimeStatus stop(ProjectConfig project, RemoteServerConfig server) {
        try (NodeClient node = open(server)) {
            String home = home(node);
            String jar = requireInstalled(node, server, home);
            Map<String, Object> request = command("stop", project, server);
            request.put("drainTimeoutSeconds", properties.getPluginDrainTimeoutSeconds());
            request.put("stopTimeoutSeconds", properties.getStopTimeoutSeconds());
            invoke(node, server, home, jar, request);
            return status(node, server, project, home, jar);
        }
    }

    public DeploymentRecord refreshDeployment(ProjectConfig project, DeploymentRecord record) {
        if (record.terminal) return record;
        RemoteServerConfig server = project.getRemoteServers().stream()
                .filter(s -> Objects.equals(s.getServerId(), record.serverId)).findFirst()
                .orElseThrow(() -> new BusinessException(404, "Deployment node no longer configured: " + record.serverId));
        try (NodeClient node = open(server)) {
            String home = home(node);
            Map<String, Object> request = command("deployment", project, server);
            request.put("deploymentId", record.deploymentId);
            update(record, invoke(node, server, home, requireInstalled(node, server, home), request));
            return record;
        }
    }

    private void update(DeploymentRecord record, JsonNode data) {
        record.phase = data.path("phase").asText("UNKNOWN");
        record.terminal = data.path("terminal").asBoolean();
        record.success = data.path("success").asBoolean();
        record.message = data.path("message").asText("");
        record.updatedAt = LocalDateTime.now();
        repository.saveDeployment(record);
    }

    private Map<String, Object> command(String action, ProjectConfig project, RemoteServerConfig server) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("action", action);
        request.put("projectKey", projectKey(project, server));
        return request;
    }

    public static String projectKey(ProjectConfig project, RemoteServerConfig server) {
        try {
            String dir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(dir.getBytes(StandardCharsets.UTF_8));
            return project.getProjectId() + "_" + HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (Exception e) { throw new BusinessException("Cannot derive remote project key", e); }
    }

    private String home(NodeClient node) {
        if (properties.getRemotePluginHome() != null && !properties.getRemotePluginHome().isBlank()) {
            return normalizeValidatedPluginHome(properties.getRemotePluginHome());
        }
        var result = node.exec("printf '%s' \"$HOME\"", properties.getSshCommandTimeoutSeconds());
        requireSuccess(result, "Cannot resolve remote user home");
        String userHome = result.stdout().trim();
        if (!userHome.startsWith("/") || userHome.contains("\n")) throw new BusinessException(400, "Remote HOME must be an absolute path");
        return userHome + "/.quick-deploy/remote-plugin";
    }

    private String currentJar(NodeClient node, String home) {
        var result = node.exec("if [ -f " + q(home + "/current.jar.path") + " ]; then cat "
                + q(home + "/current.jar.path") + "; fi", properties.getSshCommandTimeoutSeconds());
        requireSuccess(result, "Cannot read plugin installation");
        String jar = result.stdout().trim();
        if (jar.isEmpty()) return null;
        if (!jar.startsWith(home + "/plugin-") || !jar.endsWith(".jar") || jar.contains("\n")) {
            throw new BusinessException(500, "Invalid installed plugin path");
        }
        return jar;
    }

    private String requireInstalled(NodeClient node, RemoteServerConfig server, String home) {
        String jar = currentJar(node, home);
        if (jar == null) throw new BusinessException(409, "Install the remote plugin first on node " + server.getServerId());
        if (!ping(node, server, home, jar)) throw new BusinessException(409, "Remote plugin is not running on node " + server.getServerId());
        return jar;
    }

    private boolean ping(NodeClient node, RemoteServerConfig server, String home, String jar) {
        try { invoke(node, server, home, jar, Map.of("action", "ping")); return true; }
        catch (Exception ignored) { return false; }
    }

    private JsonNode invoke(NodeClient node, RemoteServerConfig server, String home, String jar,
                            Map<String, Object> request) {
        Path local = null;
        String name = "request-" + UUID.randomUUID() + ".json";
        String remote = home + "/requests/" + name;
        try {
            local = Files.createTempFile("qd-plugin-request-", ".json");
            json.writeValue(local.toFile(), request);
            requireSuccess(node.exec("umask 077; mkdir -p " + q(home + "/requests") + "; chmod 700 "
                    + q(home + "/requests"), properties.getSshCommandTimeoutSeconds()), "Cannot prepare private plugin request directory");
            node.upload(local, home + "/requests", name);
            String script = q(javaBin(server)) + " -jar " + q(jar) + " ctl --home " + q(home)
                    + " --request " + q(remote) + "; qd_rc=$?; rm -f " + q(remote) + "; exit \"$qd_rc\"";
            long commandTimeout = properties.getSshCommandTimeoutSeconds();
            if ("stop".equals(request.get("action"))) commandTimeout = Math.max(commandTimeout,
                    properties.getPluginDrainTimeoutSeconds() + properties.getStopTimeoutSeconds() + 15);
            var result = node.exec(wrap(script), commandTimeout);
            JsonNode envelope;
            try { envelope = json.readTree(result.stdout()); }
            catch (Exception e) { throw new BusinessException(502, "Plugin CLI returned invalid JSON: " + result.combinedOutput()); }
            if (envelope != null && envelope.path("ok").isBoolean() && !envelope.path("ok").asBoolean()) {
                throw new PluginRejectedException(envelope.path("error").asText(result.combinedOutput()));
            }
            if (result.exitCode() != 0 || envelope == null || !envelope.path("ok").asBoolean()) {
                throw new BusinessException(502, envelope == null ? result.combinedOutput()
                        : envelope.path("error").asText(result.combinedOutput()));
            }
            return envelope.path("data");
        } catch (IOException e) {
            throw new BusinessException("Failed to prepare plugin request: " + e.getMessage(), e);
        } finally {
            if (local != null) try { Files.deleteIfExists(local); } catch (IOException ignored) { }
        }
    }

    private static Map<String, Object> pluginInfo(RemoteServerConfig server, String home,
                                                 boolean installed, boolean running, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("serverId", server.getServerId());
        result.put("host", server.getHost());
        result.put("installed", installed);
        result.put("running", running);
        result.put("pluginHome", home);
        result.put("message", message);
        return result;
    }

    static List<String> buildConsoleLaunchArgs(List<String> baseArgs, DeployProperties properties) {
        List<String> result = new ArrayList<>(baseArgs == null ? List.of() : baseArgs);
        stripSpringOption(result, "quick-deploy.workspace-root");
        stripSpringOption(result, "quick-deploy.remote-plugin-jar");
        stripSpringOption(result, "quick-deploy.remote-plugin-home");
        stripSpringOption(result, "quick-deploy.handover-secret");
        result.add("--quick-deploy.workspace-root=" + Path.of(properties.getWorkspaceRoot()).toAbsolutePath().normalize());
        result.add("--quick-deploy.remote-plugin-jar=" + Path.of(properties.getRemotePluginJar()).toAbsolutePath().normalize());
        if (properties.getRemotePluginHome() != null && !properties.getRemotePluginHome().isBlank()) {
            result.add("--quick-deploy.remote-plugin-home="
                    + SshRemoteClient.normalizeRemotePath(properties.getRemotePluginHome().trim()));
        }
        if (properties.getApiToken() != null && !properties.getApiToken().isBlank()) {
            stripSpringOption(result, "quick-deploy.api-token");
            result.add("--quick-deploy.api-token=" + properties.getApiToken());
        }
        return result;
    }

    private static String normalizeValidatedPluginHome(String raw) {
        String configured = raw.trim();
        if (!configured.startsWith("/") || configured.contains("\n") || configured.contains("/../") || configured.endsWith("/..")) {
            throw new BusinessException(400, "quick-deploy.remote-plugin-home must be an absolute dedicated directory");
        }
        return SshRemoteClient.normalizeRemotePath(configured);
    }

    static String extractSpringOption(List<String> args, String propertyName) {
        if (args == null) return null;
        String prefix = "--" + propertyName;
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

    private static void stripSpringOption(List<String> args, String propertyName) {
        String prefix = "--" + propertyName;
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

    private static String nullable(JsonNode value, String field) {
        return value.path(field).isMissingNode() || value.path(field).isNull() ? null : value.path(field).asText();
    }
    private static String javaBin(RemoteServerConfig server) {
        return server.getPluginJavaBin() == null || server.getPluginJavaBin().isBlank() ? "java" : server.getPluginJavaBin();
    }
    static String q(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }
    private static String wrap(String script) { return "bash -lc " + q(script); }
    private static void requireSuccess(SshRemoteClient.SshExecResult result, String message) {
        if (result.exitCode() != 0) throw new BusinessException(502, message + ": " + result.combinedOutput());
    }
    private static void pause(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new BusinessException("Deployment wait interrupted; remote task continues", e); }
    }

    private static final class PluginRejectedException extends BusinessException {
        private PluginRejectedException(String message) { super(409, message); }
    }
}
