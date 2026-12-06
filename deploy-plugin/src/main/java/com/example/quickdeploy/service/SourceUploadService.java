package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.SourceUploadResult;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.ZipUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class SourceUploadService {

    private static final Logger log = LoggerFactory.getLogger(SourceUploadService.class);
    private static final DateTimeFormatter VERSION_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    private final WorkspaceRepository workspaceRepository;

    public SourceUploadService(WorkspaceRepository workspaceRepository) {
        this.workspaceRepository = workspaceRepository;
    }

    public SourceUploadResult uploadSource(String projectId, MultipartFile file, String customVersion) {
        ProjectConfig project = workspaceRepository.getWritableProject(projectId);

        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "Uploaded source archive file cannot be empty");
        }

        String originalFilename = file.getOriginalFilename() != null ? file.getOriginalFilename() : "source.zip";
        if (!originalFilename.toLowerCase().endsWith(".zip")) {
            throw new BusinessException(400, "Only .zip source archives are supported (received: " + originalFilename + ")");
        }

        ReentrantLock lock = workspaceRepository.getProjectLock(projectId);
        if (!lock.tryLock()) {
            throw new BusinessException(409, "Project [" + projectId + "] is currently busy (uploading or building). Please try again later.");
        }

        try {
            String version = StringUtils.hasText(customVersion)
                    ? customVersion.trim().replaceAll("[^a-zA-Z0-9._-]", "_")
                    : "v" + LocalDateTime.now().format(VERSION_FMT);

            Path archivesDir = workspaceRepository.getArchivesDir(projectId);
            Files.createDirectories(archivesDir);
            Path archiveFile = archivesDir.resolve("source-" + version + ".zip");

            // 1. 保存源码压缩包归档
            Files.copy(file.getInputStream(), archiveFile, StandardCopyOption.REPLACE_EXISTING);
            long sizeBytes = Files.size(archiveFile);
            String sha256 = ZipUtils.sha256Hex(archiveFile);

            // 2. 安全解压到 src 工作目录
            Path srcDir = workspaceRepository.getSourceDir(projectId);
            int extractedFiles = ZipUtils.extractZipSafely(archiveFile, srcDir);

            // 3. 校验构建描述文件是否存在 (pom.xml 或 build.gradle)
            validateBuildDescriptor(project, srcDir);

            // 4. 更新项目的最新源码版本号
            workspaceRepository.updateProject(projectId, latest -> {
                latest.setLatestSourceVersion(version);
                latest.setUpdatedAt(LocalDateTime.now());
            });

            log.info("Project [{}] uploaded source version [{}], files={}, sha256={}",
                    projectId, version, extractedFiles, sha256);

            return new SourceUploadResult(
                    projectId,
                    version,
                    originalFilename,
                    sizeBytes,
                    sha256,
                    extractedFiles,
                    srcDir.toString(),
                    LocalDateTime.now()
            );
        } catch (IOException e) {
            throw new BusinessException("Failed to process uploaded source archive: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    private void validateBuildDescriptor(ProjectConfig project, Path srcDir) throws IOException {
        if (project.getBuildTool() == BuildTool.STATIC) {
            try (var stream = Files.list(srcDir)) {
                if (stream.findAny().isEmpty()) {
                    throw new BusinessException(400, "Uploaded static ZIP archive contains no files.");
                }
            }
            return;
        }
        if (project.getBuildTool() == BuildTool.MAVEN) {
            if (!Files.exists(srcDir.resolve("pom.xml"))) {
                throw new BusinessException(400,
                        "pom.xml not found in extracted source root: " + srcDir + ". Please ensure the ZIP contains a valid Maven project.");
            }
        } else if (project.getBuildTool() == BuildTool.GRADLE) {
            if (!Files.exists(srcDir.resolve("build.gradle"))
                    && !Files.exists(srcDir.resolve("build.gradle.kts"))
                    && !Files.exists(srcDir.resolve("settings.gradle"))
                    && !Files.exists(srcDir.resolve("settings.gradle.kts"))) {
                throw new BusinessException(400,
                        "build.gradle / build.gradle.kts not found in extracted source root: " + srcDir);
            }
        }
    }
}
