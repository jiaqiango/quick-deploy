package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.BuildStatus;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.dto.BuildRequest;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.example.quickdeploy.util.LogTailUtils;
import com.example.quickdeploy.util.ZipUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

@Service
public class BuildService {

    private static final Logger log = LoggerFactory.getLogger(BuildService.class);
    private static final DateTimeFormatter BUILD_ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    private final WorkspaceRepository workspaceRepository;
    private final DeployProperties properties;
    private final DeployService deployService;
    private final Executor buildTaskExecutor;

    public BuildService(WorkspaceRepository workspaceRepository,
                        DeployProperties properties,
                        DeployService deployService,
                        @Qualifier("buildTaskExecutor") Executor buildTaskExecutor) {
        this.workspaceRepository = workspaceRepository;
        this.properties = properties;
        this.deployService = deployService;
        this.buildTaskExecutor = buildTaskExecutor;
    }

    /**
     * 触发源码编译（支持同步阻塞返回或异步后台执行）
     */
    public BuildRecord triggerBuild(String projectId, BuildRequest request) {
        ProjectConfig project = workspaceRepository.getWritableProject(projectId);
        BuildRequest req = request != null ? request : new BuildRequest();

        if (!StringUtils.hasText(project.getLatestSourceVersion())) {
            throw new BusinessException(400,
                    "Project [" + projectId + "] has no uploaded source code yet. Please upload source zip first.");
        }

        Path srcDir = workspaceRepository.getSourceDir(projectId);
        if (!Files.exists(srcDir)) {
            throw new BusinessException(400, "Source directory does not exist: " + srcDir);
        }

        String buildId = "b" + LocalDateTime.now().format(BUILD_ID_FMT);
        Path buildDir = workspaceRepository.getBuildDir(projectId, buildId);
        Path buildLogFile = buildDir.resolve("build.log");

        BuildRecord record = new BuildRecord();
        record.setBuildId(buildId);
        record.setProjectId(projectId);
        record.setSourceVersion(project.getLatestSourceVersion());
        record.setStatus(BuildStatus.PENDING);
        record.setLogFilePath(buildLogFile.toString());
        record.setStartTime(LocalDateTime.now());
        workspaceRepository.saveBuildRecord(record);

        if (req.isAsync()) {
            try {
                CompletableFuture.runAsync(() -> executeBuildInternal(project, record, req), buildTaskExecutor);
            } catch (RejectedExecutionException e) {
                record.setStatus(BuildStatus.FAILED);
                record.setErrorMessage("The build executor could not accept the task");
                record.setEndTime(LocalDateTime.now());
                workspaceRepository.saveBuildRecord(record);
                throw new BusinessException(503, record.getErrorMessage(), e);
            }
            return record;
        } else {
            return executeBuildInternal(project, record, req);
        }
    }

    private BuildRecord executeBuildInternal(ProjectConfig project, BuildRecord record, BuildRequest req) {
        String projectId = project.getProjectId();
        ReentrantLock lock = workspaceRepository.getProjectLock(projectId);
        if (!lock.tryLock()) {
            record.setStatus(BuildStatus.FAILED);
            record.setErrorMessage("Project [" + projectId + "] is currently locked by another upload or build task.");
            record.setEndTime(LocalDateTime.now());
            workspaceRepository.saveBuildRecord(record);
            if (!req.isAsync()) {
                throw new BusinessException(409, record.getErrorMessage());
            }
            return record;
        }

        boolean buildSucceeded = false;
        try {
            Path srcDir = workspaceRepository.getSourceDir(projectId);
            Path logFile = Path.of(record.getLogFilePath());
            Files.createDirectories(logFile.getParent());

            Path releaseDir = workspaceRepository.getReleaseDir(projectId, record.getBuildId());
            Files.createDirectories(releaseDir);
            Path archivedArtifact;

            if (project.getBuildTool() == BuildTool.STATIC) {
                // STATIC 模式：无需执行 Maven/Gradle 编译，直接将静态目录（或 subModulePath 子目录）归档为 dist.zip
                record.setCommandExecuted("STATIC_ARCHIVE (Pre-built frontend static files)");
                record.setStatus(BuildStatus.RUNNING);
                workspaceRepository.saveBuildRecord(record);

                Path staticRoot = StringUtils.hasText(project.getSubModulePath())
                        ? srcDir.resolve(project.getSubModulePath().trim()).normalize()
                        : srcDir;
                if (!staticRoot.startsWith(srcDir) || !Files.isDirectory(staticRoot)) {
                    throw new BusinessException(400, "Static root directory not found: " + staticRoot);
                }

                archivedArtifact = releaseDir.resolve("dist.zip");
                int packedFiles = ZipUtils.createZipFromDirectory(staticRoot, archivedArtifact);
                long sizeBytes = Files.size(archivedArtifact);

                String logMsg = String.format(
                        "[%s] STATIC build mode: packaged %d files from [%s] into [%s] (%d bytes)%n",
                        LocalDateTime.now(), packedFiles, staticRoot, archivedArtifact, sizeBytes);
                Files.writeString(logFile, logMsg, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                record.setExitCode(0);
            } else {
                List<String> command = buildCommandList(project, srcDir, req.getCustomBuildArgs());
                record.setCommandExecuted(String.join(" ", command));
                record.setStatus(BuildStatus.RUNNING);
                workspaceRepository.saveBuildRecord(record);

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.directory(srcDir.toFile());
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
                pb.redirectInput(ProcessBuilder.Redirect.from(new File(CommandUtils.isWindows() ? "NUL" : "/dev/null")));

                // 若项目指定了自定义 JDK，注入 JAVA_HOME 与 PATH
                configureJdkEnvironment(pb.environment(), project.getJdkHome());

                log.info("Starting build [{}] for project [{}]: {}", record.getBuildId(), projectId, record.getCommandExecuted());
                Process process = pb.start();

                long timeoutSeconds = Math.max(30, properties.getBuildTimeoutSeconds());
                boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);

                if (!finished) {
                    process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    throw new BusinessException(504, "Build timed out after " + timeoutSeconds + " seconds");
                }

                int exitCode = process.exitValue();
                record.setExitCode(exitCode);

                if (exitCode != 0) {
                    List<String> tailLogs = LogTailUtils.tailLines(logFile, 25);
                    throw new BusinessException(500, "Build failed with exit code " + exitCode + ". Tail logs:\n"
                            + String.join("\n", tailLogs));
                }

                // 定位编译产物 JAR / WAR 并归档至 releases/{buildId}/
                Path builtArtifact = locateBuiltArtifact(project, srcDir);
                archivedArtifact = releaseDir.resolve(builtArtifact.getFileName());
                Files.copy(builtArtifact, archivedArtifact, StandardCopyOption.REPLACE_EXISTING);
            }

            record.setArtifactFileName(archivedArtifact.getFileName().toString());
            record.setArtifactPath(archivedArtifact.toAbsolutePath().toString());
            record.setArtifactSizeBytes(Files.size(archivedArtifact));
            record.setStatus(BuildStatus.SUCCESS);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMillis(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            workspaceRepository.saveBuildRecord(record);

            // 更新项目最新成功构建号
            workspaceRepository.updateProject(projectId, latestProject -> {
                latestProject.setLatestBuildId(record.getBuildId());
                latestProject.setUpdatedAt(LocalDateTime.now());
            });

            log.info("Build [{}] succeeded for project [{}], artifact={}",
                    record.getBuildId(), projectId, archivedArtifact);
            buildSucceeded = true;
        } catch (Exception e) {
            log.error("Build [{}] failed for project [{}]: {}", record.getBuildId(), projectId, e.getMessage());
            record.setStatus(BuildStatus.FAILED);
            record.setErrorMessage(e.getMessage());
            record.setEndTime(LocalDateTime.now());
            record.setDurationMillis(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            workspaceRepository.saveBuildRecord(record);
            if (!req.isAsync()) {
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("Build failed: " + e.getMessage(), e);
            }
            return record;
        } finally {
            lock.unlock();
        }

        // 编译锁释放后再触发自动部署，避免部署异常将已成功的 BuildRecord 覆盖为 FAILED
        if (buildSucceeded && req.isAutoDeploy()) {
            try {
                DeployRequest deployRequest = new DeployRequest();
                deployRequest.setBuildId(record.getBuildId());
                deployService.deploy(projectId, deployRequest);
            } catch (Exception e) {
                log.error("Build [{}] succeeded for project [{}], but auto-deploy failed: {}",
                        record.getBuildId(), projectId, e.getMessage());
                if (!req.isAsync()) {
                    if (e instanceof BusinessException be) {
                        throw be;
                    }
                    throw new BusinessException(
                            "Build [" + record.getBuildId() + "] succeeded, but auto-deploy failed: " + e.getMessage(), e);
                }
            }
        }

        return record;
    }

    private List<String> buildCommandList(ProjectConfig project, Path srcDir, String customBuildArgs) {
        boolean isMaven = project.getBuildTool() == BuildTool.MAVEN;
        String defaultBin = isMaven ? properties.getDefaultMavenBin() : properties.getDefaultGradleBin();
        String executable = CommandUtils.resolveBuildExecutable(srcDir, defaultBin, isMaven);

        List<String> command = new ArrayList<>();
        command.add(executable);

        String argsStr = StringUtils.hasText(customBuildArgs) ? customBuildArgs : project.getBuildArgs();
        command.addAll(CommandUtils.parseSafeArgs(argsStr));

        if (isMaven) {
            // 如果配置了子模块路径，添加 -pl {subModule} -am
            if (StringUtils.hasText(project.getSubModulePath()) && !argsStr.contains("-pl ")) {
                command.add("-pl");
                command.add(project.getSubModulePath().trim());
                command.add("-am");
            }
            // 内网私服或自定义 settings.xml
            String settingsPath = StringUtils.hasText(project.getMavenSettingsPath())
                    ? project.getMavenSettingsPath()
                    : properties.getDefaultMavenSettings();
            if (StringUtils.hasText(settingsPath) && !argsStr.contains("-s ")) {
                command.add("-s");
                command.add(settingsPath.trim());
            }
            // 内网离线构建模式 (-o)
            if (project.isOfflineBuild() && !command.contains("-o") && !command.contains("--offline")) {
                command.add("-o");
            }
        } else {
            if (project.isOfflineBuild() && !command.contains("--offline")) {
                command.add("--offline");
            }
        }

        return command;
    }

    private void configureJdkEnvironment(Map<String, String> env, String jdkHome) {
        if (!StringUtils.hasText(jdkHome)) {
            return;
        }
        Path jdkPath = Path.of(jdkHome).toAbsolutePath().normalize();
        if (!Files.isDirectory(jdkPath)) {
            throw new BusinessException(400, "Configured jdkHome directory does not exist: " + jdkPath);
        }
        env.put("JAVA_HOME", jdkPath.toString());
        String pathKey = env.keySet().stream()
                .filter(k -> k.equalsIgnoreCase("PATH"))
                .findFirst()
                .orElse("PATH");
        String existingPath = env.getOrDefault(pathKey, "");
        String separator = File.pathSeparator;
        env.put(pathKey, jdkPath.resolve("bin") + separator + existingPath);
    }

    private Path locateBuiltArtifact(ProjectConfig project, Path srcDir) throws IOException {
        // 1. 若显式指定了产物相对路径，直接按路径查找
        if (StringUtils.hasText(project.getArtifactRelPath())) {
            Path explicit = srcDir.resolve(project.getArtifactRelPath().trim()).normalize();
            if (!explicit.startsWith(srcDir) || !Files.isRegularFile(explicit)) {
                throw new BusinessException(404, "Configured artifactRelPath not found after build: " + explicit);
            }
            return explicit;
        }

        // 2. 自动扫描 target/ (Maven) 或 build/libs/ (Gradle)
        Path searchBase = StringUtils.hasText(project.getSubModulePath())
                ? srcDir.resolve(project.getSubModulePath().trim()).normalize()
                : srcDir;

        Path artifactDir = project.getBuildTool() == BuildTool.MAVEN
                ? searchBase.resolve("target")
                : searchBase.resolve("build").resolve("libs");

        if (!Files.isDirectory(artifactDir)) {
            throw new BusinessException(404,
                    "Build output directory not found: " + artifactDir + ". You can configure 'subModulePath' or 'artifactRelPath' on the project.");
        }

        try (Stream<Path> files = Files.list(artifactDir)) {
            return files
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase();
                        return (name.endsWith(".jar") || name.endsWith(".war"))
                                && !name.endsWith("-sources.jar")
                                && !name.endsWith("-javadoc.jar")
                                && !name.endsWith("-plain.jar")
                                && !name.endsWith("-tests.jar");
                    })
                    // 优先选择体积最大的可执行胖包 (Spring Boot Fat JAR)
                    .max(Comparator.comparingLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0L;
                        }
                    }))
                    .orElseThrow(() -> new BusinessException(404,
                            "No executable .jar or .war artifact found in " + artifactDir));
        }
    }

    public BuildRecord getBuildRecord(String projectId, String buildId) {
        workspaceRepository.getProjectOrThrow(projectId);
        return workspaceRepository.getBuildRecordOrThrow(projectId, buildId);
    }

    public List<BuildRecord> listBuildRecords(String projectId) {
        workspaceRepository.getProjectOrThrow(projectId);
        return workspaceRepository.listBuildRecords(projectId);
    }

    public List<String> tailBuildLogs(String projectId, String buildId, int lines) {
        BuildRecord record = getBuildRecord(projectId, buildId);
        try {
            return LogTailUtils.tailLines(Path.of(record.getLogFilePath()), lines);
        } catch (IOException e) {
            throw new BusinessException("Failed to read build log: " + e.getMessage(), e);
        }
    }
}
