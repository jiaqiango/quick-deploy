package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.*;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RemotePluginConfigurationTest {
    @TempDir Path temporary;
    WorkspaceRepository repository;
    ProjectService service;

    @BeforeEach void setup() {
        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(temporary.resolve("workspaces").toString());
        repository = new WorkspaceRepository(properties, JsonMapper.builder().findAndAddModules().build());
        service = new ProjectService(repository);
    }

    @Test void historicalConfigurationRetainsRestartMode() {
        ProjectRequest request = request();
        request.setDeploymentMode(null);
        request.setReadinessPath(null);
        request.getRemoteServers().get(0).setEntryPort(null);
        ProjectConfig saved = service.saveOrUpdateProject(request);
        assertEquals(DeploymentMode.RESTART, saved.getDeploymentMode());
        assertEquals(DeploymentMode.RESTART, repository.getProjectOrThrow("test-service").getDeploymentMode());
    }

    @Test void javaPluginRequiresAnExplicitLocalReadinessPath() {
        for (String path : Arrays.asList(null, "", "http://localhost/health", "//host/health", "/health bad", "/health#fragment")) {
            ProjectRequest request = request();
            request.setReadinessPath(path);
            assertEquals(400, assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(request)).getCode());
        }
        assertEquals("/health?ready=true", service.saveOrUpdateProject(withReadiness("/health?ready=true")).getReadinessPath());
    }

    @Test void pluginRejectsMissingPrivilegedOrInvalidEntryPorts() {
        for (Integer port : Arrays.asList(null, 0, 80, 65536)) {
            ProjectRequest request = request();
            request.getRemoteServers().get(0).setEntryPort(port);
            assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(request));
        }
    }

    @Test void pluginDoesNotAcceptLegacyRestartOrStopCommands() {
        ProjectRequest restart = request();
        restart.getRemoteServers().get(0).setCustomRestartCommand("systemctl restart app");
        assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(restart));
        ProjectRequest stop = request();
        stop.getRemoteServers().get(0).setCustomStopCommand("kill 123");
        assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(stop));
    }

    @Test void trustedGatewaysRequireLiteralAddresses() {
        for (String address : List.of("gateway.example.com", "127.0.0.999", "127.0.0.1/8", "::::")) {
            ProjectRequest request = request();
            request.getRemoteServers().get(0).setTrustedProxyAddresses(List.of(address));
            assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(request));
        }
        ProjectRequest valid = request();
        valid.getRemoteServers().get(0).setTrustedProxyAddresses(List.of("127.0.0.1", "::1"));
        assertEquals(List.of("127.0.0.1", "::1"), service.saveOrUpdateProject(valid).getRemoteServers().get(0).getTrustedProxyAddresses());
    }

    @Test void staticPluginNeedsNoJavaReadinessEndpoint() {
        ProjectRequest request = request();
        request.setBuildTool(BuildTool.STATIC);
        request.setReadinessPath(null);
        assertEquals(BuildTool.STATIC, service.saveOrUpdateProject(request).getBuildTool());
    }

    @Test void deploymentListingIgnoresIncompleteAtomicWriteFiles() throws Exception {
        service.saveOrUpdateProject(request());
        DeploymentRecord record = new DeploymentRecord();
        record.projectId = "test-service";
        record.serverId = "local";
        record.deploymentId = "d_test";
        record.phase = "STARTING";
        record.startedAt = record.updatedAt = LocalDateTime.now();
        repository.saveDeployment(record);
        Files.writeString(repository.getProjectDir("test-service").resolve("deployments/.qd-write-incomplete.json"), "{");
        assertEquals(List.of("d_test"), repository.listDeployments("test-service").stream().map(r -> r.deploymentId).toList());
        assertThrows(BusinessException.class, () -> repository.getDeployment("test-service", "../project"));
    }

    @Test void concurrentBuildAndDeploymentMetadataUpdatesPreserveBothFields() throws Exception {
        service.saveOrUpdateProject(request());
        var executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            var build = executor.submit(() -> {
                start.await();
                for (int i = 0; i < 30; i++) {
                    String value = "b_" + i;
                    repository.updateProject("test-service", config -> config.setLatestBuildId(value));
                }
                return null;
            });
            var deploy = executor.submit(() -> {
                start.await();
                for (int i = 0; i < 30; i++) {
                    String value = "d_" + i;
                    repository.updateProject("test-service", config -> config.setCurrentDeployedBuildId(value));
                }
                return null;
            });
            start.countDown();
            build.get(10, TimeUnit.SECONDS);
            deploy.get(10, TimeUnit.SECONDS);
            ProjectConfig saved = repository.getProjectOrThrow("test-service");
            assertEquals("b_29", saved.getLatestBuildId());
            assertEquals("d_29", saved.getCurrentDeployedBuildId());
        } finally { executor.shutdownNow(); }
    }

    @Test void legacyConsoleProjectRetainsHistoryAndRejectsBusinessWrites() {
        ProjectConfig historical = service.saveOrUpdateProject(request());
        historical.setConsoleSelfUpdate(true);
        historical.setCurrentDeployedBuildId("historical-build");
        repository.saveProject(historical);

        assertTrue(service.getProject("test-service").isConsoleSelfUpdate());
        assertEquals("historical-build", service.getProject("test-service").getCurrentDeployedBuildId());
        assertEquals(409, assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(request())).getCode());

        DeployService deployService = new DeployService(repository, new DeployProperties());
        assertEquals(409, assertThrows(BusinessException.class, () -> deployService.deploy("test-service", null)).getCode());
        assertEquals(409, assertThrows(BusinessException.class, () -> deployService.restart("test-service", null)).getCode());
        assertEquals(409, assertThrows(BusinessException.class, () -> deployService.stop("test-service", null)).getCode());
        assertEquals(409, assertThrows(BusinessException.class, () -> deployService.installPlugin("test-service", null)).getCode());
    }

    @Test void cannotRegisterNewLegacyConsoleProject() {
        ProjectRequest request = request();
        request.setConsoleSelfUpdate(true);
        assertEquals(409, assertThrows(BusinessException.class, () -> service.saveOrUpdateProject(request)).getCode());
    }

    private ProjectRequest withReadiness(String path) {
        ProjectRequest request = request();
        request.setReadinessPath(path);
        return request;
    }

    private ProjectRequest request() {
        RemoteServerConfig node = new RemoteServerConfig();
        node.setServerId("local");
        node.setNodeType(DeployNodeType.LOCAL);
        node.setRemoteDeployDir(temporary.resolve("app").toString());
        node.setEntryPort(18080);
        ProjectRequest request = new ProjectRequest();
        request.setProjectId("test-service");
        request.setName("Test service");
        request.setDeploymentMode(DeploymentMode.REMOTE_PLUGIN);
        request.setReadinessPath("/health");
        request.setRemoteServers(List.of(node));
        return request;
    }
}
