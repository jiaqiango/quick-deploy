package com.example.quickdeploy.plugin;

import io.undertow.Undertow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class StaticSiteTest {
    @TempDir Path temporary;

    @Test
    void rejectsTraversalMissingIndexAndMutableAssetUrlsWithoutChangingOldRelease() throws Exception {
        Path releases = temporary.resolve("releases");
        Path old = StaticSite.prepare(zip("old.zip", Map.of("dist/index.html", "old", "dist/app-12345678.js", "one")), releases, "b1");
        assertThrows(IOException.class, () -> StaticSite.prepare(zip("unsafe.zip", Map.of("../escape", "bad")), releases, "bad"));
        assertFalse(Files.exists(temporary.resolve("escape")));
        assertThrows(IOException.class, () -> StaticSite.prepare(zip("no-index.zip", Map.of("app.js", "x")), releases, "no-index"));
        assertThrows(IOException.class, () -> StaticSite.prepare(zip("collision.zip", Map.of("index.html", "new", "app-12345678.js", "two")), releases, "b2"));
        assertEquals("old", Files.readString(old.resolve("index.html")));
        assertFalse(Files.exists(releases.resolve("b2")));
        try (var directories = Files.list(releases)) {
            assertEquals(1, directories.count());
        }
    }

    @Test
    void reusingBuildRequiresTheExactArchive() throws Exception {
        Path releases = temporary.resolve("releases");
        Path first = zip("first.zip", Map.of("index.html", "one"));
        Path prepared = StaticSite.prepare(first, releases, "b1");
        assertEquals(prepared, StaticSite.prepare(first, releases, "b1"));
        assertThrows(IOException.class, () -> StaticSite.prepare(zip("second.zip", Map.of("index.html", "two")), releases, "b1"));
        assertThrows(IOException.class, () -> StaticSite.prepare(first, releases, "../escape"));
    }

    @Test
    void activeHtmlAndHistoricalAssetsRemainAvailableWithCorrectCachePolicy() throws Exception {
        Path releases = temporary.resolve("releases");
        StaticSite.prepare(zip("old.zip", Map.of("index.html", "old", "assets/old-12345678.js", "old-js")), releases, "b1");
        Path active = StaticSite.prepare(zip("new.zip", Map.of("index.html", "new", "assets/new-12345678.js", "new-js")), releases, "b2");
        Undertow server = Undertow.builder().setIoThreads(1).setWorkerThreads(2).addHttpListener(0, "127.0.0.1")
                .setHandler(StaticSite.handler(active, releases)).build();
        server.start();
        try {
            int port = ((InetSocketAddress) server.getListenerInfo().get(0).getAddress()).getPort();
            HttpClient client = HttpClient.newHttpClient();
            var index = get(client, port, "/", false);
            assertEquals(200, index.statusCode());
            assertEquals("new", index.body());
            assertEquals("no-cache", index.headers().firstValue("cache-control").orElseThrow());
            var historical = get(client, port, "/assets/old-12345678.js", false);
            assertEquals(200, historical.statusCode());
            assertEquals("old-js", historical.body());
            assertTrue(historical.headers().firstValue("cache-control").orElseThrow().contains("immutable"));
            assertEquals("new-js", get(client, port, "/assets/new-12345678.js", false).body());
            assertEquals("new", get(client, port, "/orders/123", true).body());
            assertEquals(404, get(client, port, "/assets/missing.js", true).statusCode());
            assertEquals(404, get(client, port, "/.quickdeploy-sha256", false).statusCode());
        } finally {
            server.stop();
        }
    }

    private HttpResponse<String> get(HttpClient client, int port, String path, boolean html) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Accept", html ? "text/html" : "*/*").GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private Path zip(String name, Map<String, String> entries) throws IOException {
        Path target = temporary.resolve(name);
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(target))) {
            for (var entry : new LinkedHashMap<>(entries).entrySet()) {
                output.putNextEntry(new ZipEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return target;
    }
}
