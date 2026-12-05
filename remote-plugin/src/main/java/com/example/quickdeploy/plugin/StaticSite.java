package com.example.quickdeploy.plugin;

import io.undertow.server.HttpHandler;
import io.undertow.server.handlers.resource.PathResourceManager;
import io.undertow.server.handlers.resource.ResourceHandler;
import io.undertow.util.Headers;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.ZipInputStream;

/** Immutable static releases. Non-HTML URLs must keep their content across releases. */
public final class StaticSite {
    private static final String CHECKSUM = ".quickdeploy-sha256";
    private static final long MAX_EXPANDED_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_FILES = 100_000;

    private StaticSite() { }

    public static Path prepare(Path zip, Path releases, String buildId) throws IOException {
        if (buildId == null || !buildId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IOException("Invalid buildId");
        }
        Path root = releases.toAbsolutePath().normalize();
        Files.createDirectories(root);
        String checksum = digest(zip);
        Path release = root.resolve(buildId);
        if (Files.exists(release, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isSymbolicLink(release) && Files.isRegularFile(release.resolve(CHECKSUM))
                    && checksum.equals(Files.readString(release.resolve(CHECKSUM)))) {
                return release;
            }
            throw new IOException("Build already exists with different or unverified contents: " + buildId);
        }
        Path staging = root.resolve(".staging-" + UUID.randomUUID());
        Files.createDirectory(staging);
        try {
            extract(zip, staging);
            Path contents = unwrap(staging);
            if (!Files.isRegularFile(contents.resolve("index.html"))) {
                throw new IOException("Static archive must contain index.html");
            }
            verifyResourceUrls(contents, root);
            Files.writeString(contents.resolve(CHECKSUM), checksum);
            Files.move(contents, release, StandardCopyOption.ATOMIC_MOVE);
            return release;
        } finally {
            deleteTree(staging);
        }
    }

    private static void extract(Path zip, Path staging) throws IOException {
        long expanded = 0;
        int count = 0;
        byte[] buffer = new byte[16 * 1024];
        try (ZipInputStream input = new ZipInputStream(Files.newInputStream(zip))) {
            for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/") || name.matches("^[A-Za-z]:.*") || name.indexOf('\0') >= 0) {
                    throw new IOException("Unsafe ZIP entry: " + name);
                }
                Path target = staging.resolve(name).normalize();
                if (!target.startsWith(staging) || target.equals(staging)) {
                    throw new IOException("Unsafe ZIP entry: " + name);
                }
                if (name.startsWith("__MACOSX/") || name.endsWith(".DS_Store")) continue;
                if (++count > MAX_FILES) throw new IOException("Static archive contains too many entries");
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    // CREATE_NEW also rejects duplicate ZIP paths rather than silently overriding them.
                    try (OutputStream output = Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW)) {
                        int bytes;
                        while ((bytes = input.read(buffer)) != -1) {
                            expanded += bytes;
                            if (expanded > MAX_EXPANDED_BYTES) throw new IOException("Expanded static archive exceeds 2 GiB");
                            output.write(buffer, 0, bytes);
                        }
                    }
                }
            }
        }
    }

    private static Path unwrap(Path staging) throws IOException {
        if (Files.isRegularFile(staging.resolve("index.html"))) return staging;
        try (var files = Files.list(staging)) {
            var children = files.toList();
            if (children.size() == 1 && Files.isDirectory(children.get(0))) return children.get(0);
        }
        return staging;
    }

    private static void verifyResourceUrls(Path candidate, Path releases) throws IOException {
        List<Path> previous = releaseDirectories(releases);
        try (var files = Files.walk(candidate)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path relative = candidate.relativize(file);
                if (isHtml(relative.toString()) || relative.toString().equals(CHECKSUM)) continue;
                for (Path oldRelease : previous) {
                    Path old = oldRelease.resolve(relative);
                    if (Files.isRegularFile(old) && Files.mismatch(file, old) != -1) {
                        throw new IOException("Static resource URL changed contents: " + relative
                                + "; use content-hashed asset filenames");
                    }
                }
            }
        }
    }

    public static HttpHandler handler(Path activeRelease, Path releases) throws IOException {
        Path active = activeRelease.toAbsolutePath().normalize();
        List<Path> roots = new ArrayList<>();
        roots.add(active);
        for (Path previous : releaseDirectories(releases)) if (!previous.equals(active)) roots.add(previous);
        // Snapshot the release list as well as the active root: an in-flight request never changes release.
        List<ResourceHandler> handlers = roots.stream().map(root -> new ResourceHandler(
                new PathResourceManager(root, 1024)).setDirectoryListingEnabled(false)).toList();
        return exchange -> {
            String requestPath = exchange.getRelativePath();
            String relative = requestPath.startsWith("/") ? requestPath.substring(1) : requestPath;
            if (relative.isEmpty()) relative = "index.html";
            if (!safePath(relative)) {
                exchange.setStatusCode(404);
                exchange.endExchange();
                return;
            }
            boolean html = isHtml(relative);
            for (int i = 0; i < roots.size(); i++) {
                if (i > 0 && html) break;
                Path resolved = roots.get(i).resolve(relative).normalize();
                if (resolved.startsWith(roots.get(i)) && Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)
                        && noSymlinks(roots.get(i), resolved)) {
                    exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, html ? "no-cache" : "public, max-age=31536000, immutable");
                    exchange.setRelativePath("/" + relative);
                    handlers.get(i).handleRequest(exchange);
                    return;
                }
            }
            String accept = exchange.getRequestHeaders().getFirst(Headers.ACCEPT);
            String last = relative.substring(relative.lastIndexOf('/') + 1);
            if (!last.contains(".") && !relative.startsWith("assets/") && accept != null && accept.contains("text/html")) {
                exchange.setRelativePath("/index.html");
                exchange.getResponseHeaders().put(Headers.CACHE_CONTROL, "no-cache");
                handlers.get(0).handleRequest(exchange);
                return;
            }
            exchange.setStatusCode(404);
            exchange.endExchange();
        };
    }

    private static boolean safePath(String relative) {
        if (relative.indexOf('\\') >= 0 || relative.indexOf('\0') >= 0) return false;
        for (String part : relative.split("/")) if (part.startsWith(".") || part.equals("..")) return false;
        return true;
    }

    private static boolean noSymlinks(Path root, Path file) {
        Path cursor = root;
        if (Files.isSymbolicLink(root)) return false;
        for (Path part : root.relativize(file)) {
            cursor = cursor.resolve(part);
            if (Files.isSymbolicLink(cursor)) return false;
        }
        return true;
    }

    private static boolean isHtml(String path) {
        return path.toLowerCase(Locale.ROOT).endsWith(".html") || path.toLowerCase(Locale.ROOT).endsWith(".htm");
    }

    private static List<Path> releaseDirectories(Path releases) throws IOException {
        if (!Files.isDirectory(releases)) return List.of();
        try (var files = Files.list(releases)) {
            return files.filter(path -> !path.getFileName().toString().startsWith("."))
                    .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> Files.isRegularFile(path.resolve(CHECKSUM)))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        }
    }

    private static String digest(Path file) throws IOException {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[16 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) sha.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var files = Files.walk(path)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
        }
    }
}
