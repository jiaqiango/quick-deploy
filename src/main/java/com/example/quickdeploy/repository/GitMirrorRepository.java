package com.example.quickdeploy.repository;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.GitMirrorConfig;
import com.example.quickdeploy.model.GitSyncRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.stereotype.Repository;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Repository
public class GitMirrorRepository {

    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{2,64}$");
    private static final DateTimeFormatter LOG_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final Path mirrorsRoot;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, ReentrantLock> mirrorLocks = new ConcurrentHashMap<>();

    public GitMirrorRepository(DeployProperties properties, ObjectMapper objectMapper) {
        this.mirrorsRoot = Path.of(properties.getWorkspaceRoot()).toAbsolutePath().normalize().resolve("git-mirrors");
        this.objectMapper = objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        try {
            Files.createDirectories(this.mirrorsRoot);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize git-mirrors root directory: " + this.mirrorsRoot, e);
        }
    }

    public ReentrantLock getMirrorLock(String mirrorId) {
        return mirrorLocks.computeIfAbsent(mirrorId, k -> new ReentrantLock());
    }

    public Path getMirrorDir(String mirrorId) {
        if (!StringUtils.hasText(mirrorId) || !SAFE_ID_PATTERN.matcher(mirrorId).matches()) {
            throw new BusinessException(400, "Invalid mirrorId: " + mirrorId);
        }
        Path dir = mirrorsRoot.resolve(mirrorId).normalize();
        if (!dir.startsWith(mirrorsRoot)) {
            throw new BusinessException(400, "Illegal mirrorId path: " + mirrorId);
        }
        return dir;
    }

    public Path getBareRepoDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("repo.git");
    }

    public Path getShaMapFile(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("sha-map.tsv");
    }

    public Path getDefaultInboxDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("inbox");
    }

    public Path resolveInboxDir(GitMirrorConfig config) {
        if (StringUtils.hasText(config.getInboxDir())) {
            return Path.of(config.getInboxDir().trim()).toAbsolutePath().normalize();
        }
        return getDefaultInboxDir(config.getMirrorId());
    }

    public Path getProcessedDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("processed");
    }

    public Path getFailedDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("failed");
    }

    public Path getRecordsDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("records");
    }

    public Path getLogsDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("logs");
    }

    public Path getSyncLogFile(String mirrorId) {
        return getLogsDir(mirrorId).resolve("sync.log");
    }

    public Path getTempDir(String mirrorId) {
        return getMirrorDir(mirrorId).resolve("tmp");
    }

    public synchronized void saveMirror(GitMirrorConfig config) {
        try {
            String id = config.getMirrorId();
            Path dir = getMirrorDir(id);
            Files.createDirectories(dir);
            Files.createDirectories(resolveInboxDir(config));
            Files.createDirectories(getProcessedDir(id));
            Files.createDirectories(getFailedDir(id));
            Files.createDirectories(getRecordsDir(id));
            Files.createDirectories(getLogsDir(id));
            Files.createDirectories(getTempDir(id));

            Path configFile = dir.resolve("mirror.json");
            Path tmpFile = dir.resolve("mirror.json.tmp");
            objectMapper.writeValue(tmpFile.toFile(), config);
            Files.move(tmpFile, configFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            // Fallback without ATOMIC_MOVE if filesystem does not support atomic move across mounts
            try {
                Path dir = getMirrorDir(config.getMirrorId());
                objectMapper.writeValue(dir.resolve("mirror.json").toFile(), config);
            } catch (IOException inner) {
                throw new BusinessException("Failed to save git mirror config: " + inner.getMessage(), inner);
            }
        }
    }

    public Optional<GitMirrorConfig> findMirror(String mirrorId) {
        Path configFile = getMirrorDir(mirrorId).resolve("mirror.json");
        if (!Files.exists(configFile)) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(configFile.toFile(), GitMirrorConfig.class));
        } catch (IOException e) {
            throw new BusinessException("Failed to read git mirror config: " + e.getMessage(), e);
        }
    }

    public GitMirrorConfig getMirrorOrThrow(String mirrorId) {
        return findMirror(mirrorId)
                .orElseThrow(() -> new BusinessException(404, "Git mirror not found: " + mirrorId));
    }

    public List<GitMirrorConfig> listMirrors() {
        if (!Files.exists(mirrorsRoot)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(mirrorsRoot)) {
            return dirs.filter(Files::isDirectory)
                    .map(dir -> dir.resolve("mirror.json"))
                    .filter(Files::exists)
                    .map(file -> {
                        try {
                            return objectMapper.readValue(file.toFile(), GitMirrorConfig.class);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(GitMirrorConfig::getMirrorId))
                    .toList();
        } catch (IOException e) {
            throw new BusinessException("Failed to list git mirrors: " + e.getMessage(), e);
        }
    }

    public Map<String, String> loadShaMap(String mirrorId) {
        Map<String, String> map = new LinkedHashMap<>();
        Path file = getShaMapFile(mirrorId);
        if (!Files.exists(file)) {
            return map;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int tab = trimmed.indexOf('\t');
                if (tab > 0 && tab < trimmed.length() - 1) {
                    map.put(trimmed.substring(0, tab), trimmed.substring(tab + 1));
                }
            }
            return map;
        } catch (IOException e) {
            throw new BusinessException("Failed to read sha-map.tsv: " + e.getMessage(), e);
        }
    }

    public void appendShaMap(String mirrorId, List<Map.Entry<String, String>> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        try {
            Path file = getShaMapFile(mirrorId);
            Files.createDirectories(file.getParent());
            StringBuilder sb = new StringBuilder(entries.size() * 84);
            for (Map.Entry<String, String> e : entries) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            Files.writeString(file, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new BusinessException("Failed to append sha-map.tsv: " + e.getMessage(), e);
        }
    }

    public void writeFullShaMap(String mirrorId, Map<String, String> shaMap) {
        try {
            Path file = getShaMapFile(mirrorId);
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling("sha-map.tsv.tmp");
            StringBuilder sb = new StringBuilder(shaMap.size() * 84);
            for (Map.Entry<String, String> e : shaMap.entrySet()) {
                sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new BusinessException("Failed to write sha-map.tsv: " + e.getMessage(), e);
        }
    }

    public synchronized void saveSyncRecord(GitSyncRecord record) {
        try {
            Path recordsDir = getRecordsDir(record.getMirrorId());
            Files.createDirectories(recordsDir);
            Path file = recordsDir.resolve(record.getSyncId() + ".json");
            objectMapper.writeValue(file.toFile(), record);
        } catch (IOException e) {
            throw new BusinessException("Failed to save git sync record: " + e.getMessage(), e);
        }
    }

    public List<GitSyncRecord> listSyncRecords(String mirrorId) {
        Path recordsDir = getRecordsDir(mirrorId);
        if (!Files.exists(recordsDir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(recordsDir)) {
            List<GitSyncRecord> records = new ArrayList<>();
            for (Path file : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                try {
                    records.add(objectMapper.readValue(file.toFile(), GitSyncRecord.class));
                } catch (IOException ignored) {
                }
            }
            records.sort(Comparator.comparing(GitSyncRecord::getStartTime,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            return records;
        } catch (IOException e) {
            throw new BusinessException("Failed to list git sync records: " + e.getMessage(), e);
        }
    }

    public void appendLog(String mirrorId, String message) {
        try {
            Path logFile = getSyncLogFile(mirrorId);
            Files.createDirectories(logFile.getParent());
            String line = "[" + LocalDateTime.now().format(LOG_TS_FMT) + "] " + message + System.lineSeparator();
            Files.writeString(logFile, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
        }
    }
}
