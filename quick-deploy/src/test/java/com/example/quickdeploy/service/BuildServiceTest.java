package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.BuildStatus;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.dto.BuildRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * BuildService 自动部署异常隔离单元测试。
 */
class BuildServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void testAutoDeployFailureDoesNotMarkSuccessfulBuildAsFailedAndReleasesLock() throws Exception {
        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(tempDir.resolve("workspaces").toString());
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        WorkspaceRepository repository = new WorkspaceRepository(properties, mapper);

        ProjectConfig project = new ProjectConfig();
        project.setProjectId("web-app");
        project.setName("Web App");
        project.setBuildTool(BuildTool.STATIC);
        project.setLatestSourceVersion("v1.0.0");
        repository.saveProject(project);

        Path srcDir = repository.getSourceDir("web-app");
        Files.createDirectories(srcDir);
        Files.writeString(srcDir.resolve("index.html"), "<html>ok</html>");

        DeployService deployService = Mockito.mock(DeployService.class);
        Mockito.when(deployService.deploy(eq("web-app"), any()))
                .thenThrow(new BusinessException(504, "Remote SSH command timed out after 120s"));

        BuildService buildService = new BuildService(repository, properties, deployService, Runnable::run);

        BuildRequest syncReq = new BuildRequest();
        syncReq.setAsync(false);
        syncReq.setAutoDeploy(true);

        BusinessException thrown = assertThrows(
                BusinessException.class, () -> buildService.triggerBuild("web-app", syncReq));
        assertEquals(504, thrown.getCode());

        String latestBuildId = repository.getProjectOrThrow("web-app").getLatestBuildId();
        BuildRecord savedSync = repository.getBuildRecordOrThrow("web-app", latestBuildId);
        assertEquals(BuildStatus.SUCCESS, savedSync.getStatus());
        assertFalse(repository.getProjectLock("web-app").isLocked());

        BuildRequest asyncReq = new BuildRequest();
        asyncReq.setAsync(true);
        asyncReq.setAutoDeploy(true);

        BuildRecord asyncRecord = buildService.triggerBuild("web-app", asyncReq);
        BuildRecord savedAsync = repository.getBuildRecordOrThrow("web-app", asyncRecord.getBuildId());
        assertEquals(BuildStatus.SUCCESS, savedAsync.getStatus());
        assertFalse(repository.getProjectLock("web-app").isLocked());
    }
}
