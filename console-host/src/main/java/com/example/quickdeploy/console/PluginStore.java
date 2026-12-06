package com.example.quickdeploy.console;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.ConsoleProperties;
import com.example.quickdeploy.util.ZipUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@Component
class PluginStore {
    private static final Logger log = LoggerFactory.getLogger(PluginStore.class);
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final long MAX_EXTRACTED_BYTES = 500L * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;

    private final Path root;
    private final Path seedDir;
    private final ObjectMapper json;

    PluginStore(ConsoleProperties properties, ObjectMapper json) {
        root = properties.getConsolePluginsDir().toAbsolutePath().normalize();
        seedDir = properties.getConsolePluginSeedDir().toAbsolutePath().normalize();
        this.json = json;
    }

    record Manifest(String id, String version, int apiVersion, String apiPrefix, String entryPage) {
    }

    record Installed(Manifest manifest, Path directory) {
        String version() { return manifest.version(); }
        Path web() { return directory.resolve("web"); }
    }

    Installed install(PluginDefinition definition, InputStream bundle) throws IOException {
        Path versions = versionsDir(definition);
        Files.createDirectories(versions);
        Path staging = Files.createTempDirectory(versions, ".upload-");
        try {
            extract(bundle, staging);
            Manifest manifest = readManifest(definition, staging);
            Path destination = versions.resolve(manifest.version());
            synchronized (this) {
                if (Files.exists(destination)) {
                    if (sameContents(staging, destination)) {
                        return new Installed(manifest, destination);
                    }
                    throw new BusinessException(409, "Plugin version already contains different files. Use a new version.");
                }
                Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
            }
            return new Installed(manifest, destination);
        } finally {
            removeStaging(staging);
        }
    }

    Installed load(PluginDefinition definition, String version) throws IOException {
        Path directory = versionsDir(definition).resolve(requireVersion(version));
        if (!Files.isDirectory(directory)) {
            throw new BusinessException(404, "Plugin version not found: " + version);
        }
        Manifest manifest = readManifest(definition, directory);
        if (!version.equals(manifest.version())) {
            throw new BusinessException(400, "Plugin version does not match its installed directory");
        }
        return new Installed(manifest, directory);
    }

    List<String> versions(PluginDefinition definition) {
        Path directory = versionsDir(definition);
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (var entries = Files.list(directory)) {
            return entries.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> VERSION.matcher(name).matches())
                    .sorted(Comparator.reverseOrder()).toList();
        } catch (IOException e) {
            log.warn("Cannot list versions of {}", definition.id, e);
            return List.of();
        }
    }

    String activeVersion(PluginDefinition definition) throws IOException {
        Path pointer = root.resolve(definition.id).resolve("active");
        if (Files.notExists(pointer)) {
            return null;
        }
        if (Files.size(pointer) > 128) {
            throw new IOException("Invalid active version pointer");
        }
        return requireVersion(Files.readString(pointer).trim());
    }

    void setActiveVersion(PluginDefinition definition, String version) throws IOException {
        Path directory = root.resolve(definition.id);
        Path staged = Files.createTempFile(directory, ".active-", ".tmp");
        try {
            Files.writeString(staged, requireVersion(version) + "\n");
            Files.move(staged, directory.resolve("active"),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException e) {
                log.warn("Cannot remove temporary plugin pointer {}", staged, e);
            }
        }
    }

    Path seed(PluginDefinition definition) {
        return seedDir.resolve(definition.id + ".zip");
    }

    Path web(PluginDefinition definition, String version) {
        return versionsDir(definition).resolve(requireVersion(version)).resolve("web");
    }

    private Path versionsDir(PluginDefinition definition) {
        return root.resolve(definition.id).resolve("versions");
    }

    private Manifest readManifest(PluginDefinition definition, Path directory) throws IOException {
        Manifest manifest;
        Path manifestPath = directory.resolve("plugin.json");
        if (!Files.isRegularFile(manifestPath) || Files.size(manifestPath) > 16_384) {
            throw new BusinessException(400, "A valid plugin.json is required");
        }
        try (InputStream stream = Files.newInputStream(manifestPath)) {
            manifest = json.readValue(stream, Manifest.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BusinessException(400, "Invalid plugin.json", e);
        }
        if (manifest == null || !definition.id.equals(manifest.id()) || manifest.apiVersion() != 1
                || !definition.apiPrefix.equals(manifest.apiPrefix()) || !definition.entryPage().equals(manifest.entryPage())) {
            throw new BusinessException(400, "Plugin ID, API version, API prefix or entry page is incompatible");
        }
        requireVersion(manifest.version());
        if (!Files.isRegularFile(directory.resolve("plugin.jar"))) {
            throw new BusinessException(400, "Plugin bundle must contain plugin.jar");
        }
        for (String page : definition.pages) {
            if (!Files.isRegularFile(directory.resolve("web").resolve(page))) {
                throw new BusinessException(400, "Plugin bundle is missing " + page);
            }
        }
        return manifest;
    }

    private static String requireVersion(String version) {
        if (version == null || !VERSION.matcher(version).matches()) {
            throw new BusinessException(400, "Invalid plugin version");
        }
        return version;
    }

    private static void extract(InputStream bundle, Path staging) throws IOException {
        try (var zip = new ZipInputStream(bundle)) {
            byte[] buffer = new byte[32 * 1024];
            long total = 0;
            int entries = 0;
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (++entries > MAX_ENTRIES) {
                    throw new BusinessException(413, "Plugin bundle contains too many entries");
                }
                String name = entry.getName();
                Path destination = staging.resolve(name).normalize();
                if (name.startsWith("/") || name.indexOf('\\') >= 0 || !destination.startsWith(staging)
                        || destination.equals(staging)) {
                    throw new BusinessException(400, "Invalid path in plugin bundle");
                }
                if (entry.isDirectory()) {
                    if (zip.read() != -1) {
                        throw new BusinessException(400, "Directory in plugin bundle contains file data");
                    }
                    Files.createDirectories(destination);
                    continue;
                }
                Files.createDirectories(destination.getParent());
                try (OutputStream output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW)) {
                    for (int read; (read = zip.read(buffer)) != -1; ) {
                        total += read;
                        if (total > MAX_EXTRACTED_BYTES) {
                            throw new BusinessException(413, "Extracted plugin bundle exceeds the size limit");
                        }
                        output.write(buffer, 0, read);
                    }
                }
            }
        } catch (java.util.zip.ZipException | java.nio.file.FileAlreadyExistsException | InvalidPathException e) {
            throw new BusinessException(400, "Invalid plugin bundle ZIP", e);
        }
    }

    private static boolean sameContents(Path first, Path second) throws IOException {
        try (var firstTree = Files.walk(first); var secondTree = Files.walk(second)) {
            List<Path> firstFiles = firstTree.filter(Files::isRegularFile).map(first::relativize).sorted().toList();
            List<Path> secondFiles = secondTree.filter(Files::isRegularFile).map(second::relativize).sorted().toList();
            if (!firstFiles.equals(secondFiles)) {
                return false;
            }
            for (Path file : firstFiles) {
                if (Files.mismatch(first.resolve(file), second.resolve(file)) != -1) {
                    return false;
                }
            }
            return true;
        }
    }

    private static void removeStaging(Path staging) {
        if (Files.isDirectory(staging)) {
            try {
                ZipUtils.cleanDirectory(staging);
                if (Files.exists(staging)) {
                    log.warn("Incomplete cleanup of temporary plugin files {}", staging);
                }
            } catch (IOException e) {
                log.warn("Cannot remove temporary plugin files {}", staging, e);
            }
        }
    }
}
