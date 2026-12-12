package com.example.quickdeploy.console;

import com.example.quickdeploy.wire.ApiEnvelope;
import com.example.quickdeploy.wire.EncryptedRecords;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import javax.tools.ToolProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class PluginHotSwapTest {
    @TempDir Path temp;
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private URI base;

    @Test
    void stagesAndSwitchesBundlesWithoutInterruptingTomcatOrOldWork() throws Exception {
        byte[] deploy = fixtureJar(PluginDefinition.DEPLOY);
        byte[] database = fixtureJar(PluginDefinition.DATABASE);
        byte[] files = fixtureJar(PluginDefinition.FILES);
        try (var context = start()) {
            assertEquals(200, get("/").statusCode());
            assertEquals(200, get("/plugins.html").statusCode());
            assertEquals(200, get("/internal/self-update/ready").statusCode());
            assertEquals(503, get("/api/projects").statusCode());
            assertEquals(503, get("/api/files").statusCode());
            assertEquals(415, client.send(HttpRequest.newBuilder(base.resolve("/api/databases")).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(401, secure("GET", "/api/databases", null, null, null, false).statusCode());
            assertEquals(401, secure("POST", "/api/databases", "{}", null, null, false).statusCode());
            assertEquals(403, multipart("/api/console/plugins/database/versions", database, false).statusCode());

            install(PluginDefinition.DATABASE, "db1", database);
            activate("database", "db1");
            waitFor("database", "ACTIVE", "db1");
            install(PluginDefinition.FILES, "f1", files);
            activate("files", "f1");
            waitFor("files", "ACTIVE", "f1");
            assertEquals("f1", get("/api/files").body());
            assertEquals("f1:3", multipart("/api/files/upload", new byte[]{1, 2, 3}, false).body());
            assertTrue(get("/files.html").body().contains("plugin-assets/files/f1/assets/client.js"));
            install(PluginDefinition.DEPLOY, "v1", deploy);
            activate("deploy", "v1");
            waitFor("deploy", "ACTIVE", "v1");
            assertEquals("v1:3", multipart("/api/projects/upload", new byte[]{1, 2, 3}, false).body());
            verifyEncryptedReplayAndIntegrity();
            assertTrue(get("/projects.html").body().contains("plugin-assets/deploy/v1/assets/client.js"));

            post("/api/projects/tasks", "", false);
            post("/api/projects/tasks", "", false);
            var slow = CompletableFuture.supplyAsync(() -> {
                try {
                    return get("/api/projects/slow");
                } catch (Exception e) {
                    throw new CompletionException(e);
                }
            });
            waitForFile("v1-task-1");
            waitForFile("v1-http");
            assertFalse(Files.exists(temp.resolve("v1-task-2")));

            install(PluginDefinition.DEPLOY, "v2", deploy);
            activate("deploy", "v2");
            waitFor("deploy", "WAITING_FOR_IDLE", "v1");
            assertEquals("v1", get("/api/projects").body());
            assertEquals("db1", get("/api/databases").body());
            Files.createFile(temp.resolve("release-task-1"));
            waitForFile("v1-task-2");
            waitFor("deploy", "WAITING_FOR_IDLE", "v1");
            Files.createFile(temp.resolve("release-task-2"));
            waitFor("deploy", "WAITING_FOR_IDLE", "v1");
            Files.createFile(temp.resolve("release-http"));
            assertEquals("v1", slow.get(5, TimeUnit.SECONDS).body());
            waitFor("deploy", "ACTIVE", "v2");
            waitForFile("v1.closed");
            assertEquals("v2", get("/api/projects").body());
            assertEquals("/* v1 */", get("/plugin-assets/deploy/v1/assets/client.js").body());
            assertEquals(base.getPort(), context.getWebServer().getPort());

            install(PluginDefinition.DEPLOY, "bad", deploy);
            activate("deploy", "bad");
            waitFor("deploy", "FAILED", "v2");
            assertEquals("v2", get("/api/projects").body());
            assertEquals("db1", get("/api/databases").body());
            assertEquals(200, get("/plugins.html").statusCode());

            activate("deploy", "v1");
            waitFor("deploy", "ACTIVE", "v1");
            assertEquals("v1", get("/api/projects").body());
        }

        try (var context = start()) {
            waitFor("database", "ACTIVE", "db1");
            waitFor("files", "ACTIVE", "f1");
            waitFor("deploy", "ACTIVE", "v1");
            assertEquals("v1", get("/api/projects").body());
            assertEquals("f1", get("/api/files").body());
        }
    }

    @Test
    void waitsForOldScheduledWorkAndRunsNewSchedulerAfterSwitch() throws Exception {
        byte[] git = fixtureJar(PluginDefinition.GIT_MIRROR);
        try (var context = start()) {
            install(PluginDefinition.GIT_MIRROR, "g1", git);
            activate("git-mirror", "g1");
            waitFor("git-mirror", "ACTIVE", "g1");
            Files.createFile(temp.resolve("start-scheduled"));
            waitForFile("g1-scheduled");
            install(PluginDefinition.GIT_MIRROR, "g2", git);
            activate("git-mirror", "g2");
            waitFor("git-mirror", "WAITING_FOR_IDLE", "g1");
            assertEquals("g1", get("/api/git-mirrors").body());
            assertTrue(Files.notExists(temp.resolve("g2-scheduled")));
            Files.createFile(temp.resolve("release-scheduled"));
            waitFor("git-mirror", "ACTIVE", "g2");
            waitForFile("g1.closed");
            waitForFile("g2-scheduled");
        }
    }

    private ServletWebServerApplicationContext start() {
        var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(QuickDeployApplication.class)
                .run("--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                        "--quick-deploy.console-plugins-dir=" + temp.resolve("state"),
                        "--quick-deploy.console-plugin-seed-dir=" + temp.resolve("seeds"),
                        "--quick-deploy.api-token=deploy-test", "--quick-deploy.plugin-admin-token=admin-test",
                        "--fixture.directory=" + temp);
        base = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
        return context;
    }

    private void verifyEncryptedReplayAndIntegrity() throws Exception {
        var envelope = new ApiEnvelope.Request(ApiEnvelope.randomId(), Instant.now().getEpochSecond(), "GET",
                "/api/projects", "deploy-test", null, null, null, ApiEnvelope.randomId(), ApiEnvelope.randomId());
        byte[] encoded = encrypt(envelope, new byte[0]);
        assertFalse(new String(encoded, StandardCharsets.ISO_8859_1).contains("deploy-test"));
        assertEquals(200, exchange(envelope, encoded).statusCode());
        assertEquals(409, exchange(envelope, encoded).statusCode());

        var tampered = new ApiEnvelope.Request(ApiEnvelope.randomId(), Instant.now().getEpochSecond(), "GET",
                "/api/projects", "deploy-test", null, null, null, ApiEnvelope.randomId(), ApiEnvelope.randomId());
        encoded = encrypt(tampered, new byte[0]);
        encoded[encoded.length - 1] ^= 1;
        assertEquals(400, exchange(tampered, encoded).statusCode());
    }

    private byte[] encrypt(ApiEnvelope.Request envelope, byte[] body) throws Exception {
        var publicKey = get(ApiEnvelope.KEY_PATH);
        assertEquals(200, publicKey.statusCode(), publicKey.body());
        var key = json.readValue(publicKey.body(), ApiEnvelope.PublicMaterial.class);
        var bytes = new ByteArrayOutputStream();
        ApiEnvelope.writeRequest(bytes, key, envelope);
        EncryptedRecords.encrypt(new ByteArrayInputStream(body), bytes, envelope.requestIkm(), ApiEnvelope.MAX_BODY_BYTES);
        return bytes.toByteArray();
    }

    private Reply exchange(ApiEnvelope.Request envelope, byte[] bytes) throws Exception {
        var reply = client.send(HttpRequest.newBuilder(base.resolve(ApiEnvelope.EXCHANGE_PATH))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", ApiEnvelope.MEDIA_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, reply.statusCode());
        assertEquals(ApiEnvelope.MEDIA_TYPE, reply.headers().firstValue("Content-Type").orElseThrow());
        try (var decrypted = EncryptedRecords.decrypt(new ByteArrayInputStream(reply.body()), envelope.responseIkm(), 1_048_576)) {
            int status = ApiEnvelope.readResponse(decrypted).status();
            return new Reply(status, new String(decrypted.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private void install(PluginDefinition definition, String version, byte[] jar) throws Exception {
        var archive = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(archive)) {
            var manifest = new PluginStore.Manifest(definition.id, version, 1, definition.apiPrefix, definition.entryPage());
            entry(zip, "plugin.json", json.writeValueAsBytes(manifest));
            entry(zip, "plugin.jar", jar);
            for (String page : definition.pages) {
                entry(zip, "web/" + page, "<script src=\"{{PLUGIN_ASSETS}}/assets/client.js\"></script>".getBytes(StandardCharsets.UTF_8));
            }
            entry(zip, "web/assets/client.js", ("/* " + version + " */").getBytes(StandardCharsets.UTF_8));
        }
        var response = multipart("/api/console/plugins/" + definition.id + "/versions", archive.toByteArray(), true);
        assertEquals(201, response.statusCode(), response.body());
    }

    private void activate(String id, String version) throws Exception {
        var response = post("/api/console/plugins/" + id + "/activate",
                json.writeValueAsString(new PluginAdminController.VersionRequest(version)), true);
        assertEquals(202, response.statusCode(), response.body());
    }

    private void waitFor(String id, String phase, String version) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            var response = get("/api/console/plugins");
            assertEquals(200, response.statusCode());
            for (JsonNode status : json.readTree(response.body()).path("data")) {
                if (status.path("id").asText().equals(id)) {
                    assertEquals(phase, status.path("phase").asText(), status.toString());
                    assertEquals(version, status.path("activeVersion").asText());
                    return;
                }
            }
            fail("Missing plugin " + id);
        });
    }

    private void waitForFile(String name) {
        await().atMost(Duration.ofSeconds(8)).until(() -> Files.exists(temp.resolve(name)));
    }

    private record Reply(int statusCode, String body) {}

    private Reply get(String path) throws Exception {
        if (path.startsWith("/api/") && !path.equals(ApiEnvelope.KEY_PATH)) {
            return secure("GET", path, null, null, "deploy-test", false);
        }
        var reply = client.send(HttpRequest.newBuilder(base.resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(reply.statusCode(), reply.body());
    }

    private Reply post(String path, String content, boolean admin) throws Exception {
        return secure("POST", path, content, null, "deploy-test", admin);
    }

    private Reply multipart(String path, byte[] contents, boolean admin) throws Exception {
        return secure("POST", path, null, contents, "deploy-test", admin);
    }

    private Reply secure(String method, String path, String body, byte[] file, String token, boolean admin) throws Exception {
        String contentType = file != null ? "application/octet-stream" : body == null ? null : "application/json";
        var envelope = new ApiEnvelope.Request(ApiEnvelope.randomId(), Instant.now().getEpochSecond(), method,
                path, token, admin ? "admin-test" : null, contentType, file == null ? null : "upload.zip",
                ApiEnvelope.randomId(), ApiEnvelope.randomId());
        byte[] payload = file != null ? file : body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        return exchange(envelope, encrypt(envelope, payload));
    }

    private byte[] fixtureJar(PluginDefinition definition) throws IOException {
        Path fixture = Files.createDirectory(temp.resolve("fixture-" + definition.id));
        Path source = fixture.resolve("FixturePlugin.java");
        try (var template = getClass().getResourceAsStream("/FixturePlugin.java")) {
            assertNotNull(template);
            Files.writeString(source, new String(template.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("FIXTURE_PREFIX", definition.apiPrefix));
        }
        Path classes = Files.createDirectory(fixture.resolve("classes"));
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-classpath", classpath,
                "-d", classes.toString(), source.toString()));
        var bytes = new ByteArrayOutputStream();
        try (var jar = new JarOutputStream(bytes); var files = Files.walk(classes)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                entry(jar, classes.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file));
            }
            entry(jar, "META-INF/services/com.example.quickdeploy.spi.ConsolePlugin",
                    "fixture.FixturePlugin\n".getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String name, byte[] contents) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(contents);
        zip.closeEntry();
    }
}
