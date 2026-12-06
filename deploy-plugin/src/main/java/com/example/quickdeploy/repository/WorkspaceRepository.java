package com.example.quickdeploy.repository;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.DeploymentRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.function.Consumer;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

@Repository
public class WorkspaceRepository {

    private final Path workspaceRoot;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, ReentrantLock> projectLocks = new ConcurrentHashMap<>();

    public WorkspaceRepository(DeployProperties properties, ObjectMapper objectMapper) {
        this.workspaceRoot = Path.of(properties.getWorkspaceRoot()).toAbsolutePath().normalize();
        this.objectMapper = objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        try {
            Files.createDirectories(this.workspaceRoot);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize workspace root directory: " + this.workspaceRoot, e);
        }
    }

    public ReentrantLock getProjectLock(String projectId) {
        return projectLocks.computeIfAbsent(projectId, k -> new ReentrantLock());
    }

    public Path getProjectDir(String projectId) {
        Path dir = workspaceRoot.resolve(projectId).normalize();
        if (!dir.startsWith(workspaceRoot)) {
            throw new BusinessException(400, "Invalid projectId path: " + projectId);
        }
        return dir;
    }

    public Path getArchivesDir(String projectId) {
        return getProjectDir(projectId).resolve("archives");
    }

    public Path getSourceDir(String projectId) {
        return getProjectDir(projectId).resolve("src");
    }

    public Path getBuildsDir(String projectId) {
        return getProjectDir(projectId).resolve("builds");
    }

    public Path getBuildDir(String projectId, String buildId) {
        return getBuildsDir(projectId).resolve(buildId);
    }

    public Path getReleasesDir(String projectId) {
        return getProjectDir(projectId).resolve("releases");
    }

    public Path getReleaseDir(String projectId, String buildId) {
        return getReleasesDir(projectId).resolve(buildId);
    }

    public Path getRunDir(String projectId) {
        return getProjectDir(projectId).resolve("run");
    }

    public Path getPidFile(String projectId) {
        return getRunDir(projectId).resolve("app.pid");
    }

    public Path getLogsDir(String projectId) {
        return getProjectDir(projectId).resolve("logs");
    }

    public Path getRuntimeLogFile(String projectId) {
        return getLogsDir(projectId).resolve("app.log");
    }

    public synchronized void saveProject(ProjectConfig config) {
        try {
            Path projectDir = getProjectDir(config.getProjectId());
            Files.createDirectories(projectDir);
            Files.createDirectories(getArchivesDir(config.getProjectId()));
            Files.createDirectories(getSourceDir(config.getProjectId()));
            Files.createDirectories(getBuildsDir(config.getProjectId()));
            Files.createDirectories(getReleasesDir(config.getProjectId()));
            Files.createDirectories(getRunDir(config.getProjectId()));
            Files.createDirectories(getLogsDir(config.getProjectId()));

            Path configFile = projectDir.resolve("project.json");
            writeJsonAtomically(configFile, config);
        } catch (IOException e) {
            throw new BusinessException("Failed to save project metadata: " + e.getMessage(), e);
        }
    }

    /** Serialize read/modify/write together so deployment cannot overwrite a concurrent build or edit. */
    public synchronized ProjectConfig updateProject(String projectId, Consumer<ProjectConfig> update) {
        ProjectConfig config = findProject(projectId).orElseGet(() -> {
            ProjectConfig created = new ProjectConfig();
            created.setProjectId(projectId);
            created.setCreatedAt(java.time.LocalDateTime.now());
            return created;
        });
        update.accept(config);
        saveProject(config);
        return config;
    }

    public synchronized void saveDeployment(DeploymentRecord record) {
        try {
            Path dir = getProjectDir(record.projectId).resolve("deployments");
            Files.createDirectories(dir);
            writeJsonAtomically(dir.resolve(safeDeploymentId(record.deploymentId) + ".json"), record);
        } catch (IOException e) {
            throw new BusinessException("Failed to save deployment record: " + e.getMessage(), e);
        }
    }

    public DeploymentRecord getDeployment(String projectId, String deploymentId) {
        Path path = getProjectDir(projectId).resolve("deployments").resolve(safeDeploymentId(deploymentId) + ".json");
        if (!Files.isRegularFile(path)) throw new BusinessException(404, "Deployment not found: " + deploymentId);
        try {
            return objectMapper.readValue(path.toFile(), DeploymentRecord.class);
        } catch (IOException e) {
            throw new BusinessException("Failed to read deployment record: " + e.getMessage(), e);
        }
    }

    public List<DeploymentRecord> listDeployments(String projectId) {
        Path dir = getProjectDir(projectId).resolve("deployments");
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> paths = Files.list(dir)) {
            return paths.filter(p -> p.getFileName().toString().matches("[A-Za-z0-9_-]{1,100}\\.json"))
                    .map(p -> getDeployment(projectId, p.getFileName().toString().replaceFirst("\\.json$", "")))
                    .sorted(Comparator.comparing((DeploymentRecord r) -> r.startedAt,
                            Comparator.nullsLast(Comparator.reverseOrder())))
                    .toList();
        } catch (IOException e) {
            throw new BusinessException("Failed to list deployment records: " + e.getMessage(), e);
        }
    }

    private static String safeDeploymentId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new BusinessException(400, "Invalid deploymentId");
        }
        return id;
    }

    private void writeJsonAtomically(Path path, Object value) throws IOException {
        Path temporary = Files.createTempFile(path.getParent(), ".qd-write-", ".json");
        try {
            objectMapper.writeValue(temporary.toFile(), value);
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public Optional<ProjectConfig> findProject(String projectId) {
        Path configFile = getProjectDir(projectId).resolve("project.json");
        if (!Files.exists(configFile)) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(configFile.toFile(), ProjectConfig.class));
        } catch (IOException e) {
            throw new BusinessException("Failed to read project metadata: " + e.getMessage(), e);
        }
    }

    public ProjectConfig getProjectOrThrow(String projectId) {
        return findProject(projectId)
                .orElseThrow(() -> new BusinessException(404, "Project not found: " + projectId));
    }

    public ProjectConfig getWritableProject(String projectId) {
        ProjectConfig project = getProjectOrThrow(projectId);
        requireWritable(project);
        return project;
    }

    public static void requireWritable(ProjectConfig project) {
        if (project.isConsoleSelfUpdate()) {
            throw new BusinessException(409, "Legacy console self-update projects are read-only. Use console plugin management.");
        }
    }

    public List<ProjectConfig> listProjects() {
        if (!Files.exists(workspaceRoot)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(workspaceRoot)) {
            return dirs.filter(Files::isDirectory)
                    .map(dir -> dir.resolve("project.json"))
                    .filter(Files::exists)
                    .map(file -> {
                        try {
                            return objectMapper.readValue(file.toFile(), ProjectConfig.class);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(ProjectConfig::getProjectId))
                    .toList();
        } catch (IOException e) {
            throw new BusinessException("Failed to list projects: " + e.getMessage(), e);
        }
    }

    public synchronized void saveBuildRecord(BuildRecord record) {
        try {
            Path buildDir = getBuildDir(record.getProjectId(), record.getBuildId());
            Files.createDirectories(buildDir);
            Path buildFile = buildDir.resolve("build.json");
            writeJsonAtomically(buildFile, record);
        } catch (IOException e) {
            throw new BusinessException("Failed to save build record: " + e.getMessage(), e);
        }
    }

    public Optional<BuildRecord> findBuildRecord(String projectId, String buildId) {
        Path buildFile = getBuildDir(projectId, buildId).resolve("build.json");
        if (!Files.exists(buildFile)) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(buildFile.toFile(), BuildRecord.class));
        } catch (IOException e) {
            throw new BusinessException("Failed to read build record: " + e.getMessage(), e);
        }
    }

    public BuildRecord getBuildRecordOrThrow(String projectId, String buildId) {
        return findBuildRecord(projectId, buildId)
                .orElseThrow(() -> new BusinessException(404, "Build record not found: " + buildId));
    }

    public List<BuildRecord> listBuildRecords(String projectId) {
        Path buildsDir = getBuildsDir(projectId);
        if (!Files.exists(buildsDir)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(buildsDir)) {
            return dirs.filter(Files::isDirectory)
                    .map(dir -> dir.resolve("build.json"))
                    .filter(Files::exists)
                    .map(file -> {
                        try {
                            return objectMapper.readValue(file.toFile(), BuildRecord.class);
                        } catch (IOException e) {
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(BuildRecord::getStartTime, Comparator.nullsLast(Comparator.reverseOrder())))
                    .toList();
        } catch (IOException e) {
            throw new BusinessException("Failed to list build records: " + e.getMessage(), e);
        }
    }

    public void writePid(String projectId, long pid) {
        try {
            Path pidFile = getPidFile(projectId);
            Files.createDirectories(pidFile.getParent());
            Files.writeString(pidFile, String.valueOf(pid), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new BusinessException("Failed to write PID file: " + e.getMessage(), e);
        }
    }

    public Optional<Long> readPid(String projectId) {
        Path pidFile = getPidFile(projectId);
        if (!Files.exists(pidFile)) {
            return Optional.empty();
        }
        try {
            String content = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(Long.parseLong(content));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public void deletePidFile(String projectId) {
        try {
            Files.deleteIfExists(getPidFile(projectId));
        } catch (IOException ignored) {
        }
    }
}
