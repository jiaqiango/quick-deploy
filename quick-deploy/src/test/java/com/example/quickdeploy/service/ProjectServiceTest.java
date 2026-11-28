package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.DeployNodeType;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.SshAuthType;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 部署节点配置校验：本地节点免 SSH 凭据，远程 SSH 节点校验不回归。
 */
class ProjectServiceTest {

    @TempDir
    Path tempDir;

    private ProjectService service;
    private WorkspaceRepository repository;

    @BeforeEach
    void setUp() {
        DeployProperties properties = new DeployProperties();
        properties.setWorkspaceRoot(tempDir.toString());
        repository = new WorkspaceRepository(properties, new ObjectMapper().registerModule(new JavaTimeModule()));
        service = new ProjectService(repository);
    }

    @Test
    void savesLocalNodeWithoutSshCredentialsAndNormalizesConnectionFields() {
        Assumptions.assumeFalse(CommandUtils.isWindows());
        RemoteServerConfig node = new RemoteServerConfig();
        node.setServerId("local-1");
        node.setNodeType(DeployNodeType.LOCAL);
        node.setRemoteDeployDir(tempDir.resolve("apps/demo") + "/");
        node.setPassword("leftover-secret");
        node.setPrivateKeyPath("/root/.ssh/id_rsa");

        ProjectConfig saved = service.saveOrUpdateProject(request(node));
        RemoteServerConfig result = saved.getRemoteServers().get(0);
        assertEquals(DeployNodeType.LOCAL, result.getNodeType());
        assertTrue(result.isLocal());
        assertEquals("localhost", result.getHost());
        assertEquals(System.getProperty("user.name"), result.getUsername());
        assertEquals(0, result.getPort());
        assertNull(result.getPassword());
        assertNull(result.getPrivateKeyPath());
        assertEquals(tempDir.resolve("apps/demo").toString(), result.getRemoteDeployDir());

        // 落盘后再读回仍免凭据可用
        assertEquals(DeployNodeType.LOCAL, repository.getProjectOrThrow("demo-app").getRemoteServers().get(0).getNodeType());
    }

    @Test
    void rejectsLocalNodeWithRelativeOrSystemDeployDir() {
        Assumptions.assumeFalse(CommandUtils.isWindows());
        RemoteServerConfig relative = localNode("apps/demo");
        assertEquals(400, assertThrows(BusinessException.class,
                () -> service.saveOrUpdateProject(request(relative))).getCode());

        for (String dir : List.of("/", "/etc", "/usr", "/var", "/home")) {
            RemoteServerConfig unsafe = localNode(dir);
            BusinessException error = assertThrows(BusinessException.class,
                    () -> service.saveOrUpdateProject(request(unsafe)));
            assertEquals(400, error.getCode());
            assertTrue(error.getMessage().contains("系统目录"), error.getMessage());
        }
    }

    @Test
    void stillRequiresSshCredentialsAndHostForRemoteNodes() {
        RemoteServerConfig noPassword = new RemoteServerConfig();
        noPassword.setServerId("node-1");
        noPassword.setHost("10.0.0.10");
        noPassword.setRemoteDeployDir("/opt/apps/demo");
        assertTrue(assertThrows(BusinessException.class,
                () -> service.saveOrUpdateProject(request(noPassword))).getMessage().contains("password"));

        RemoteServerConfig noHost = new RemoteServerConfig();
        noHost.setServerId("node-2");
        noHost.setPassword("secret");
        noHost.setRemoteDeployDir("/opt/apps/demo");
        assertTrue(assertThrows(BusinessException.class,
                () -> service.saveOrUpdateProject(request(noHost))).getMessage().contains("host"));

        noHost.setHost("10.0.0.11");
        ProjectConfig saved = service.saveOrUpdateProject(request(noHost));
        assertEquals(DeployNodeType.SSH, saved.getRemoteServers().get(0).getNodeType());
        assertEquals(SshAuthType.PASSWORD, saved.getRemoteServers().get(0).getAuthType());
        assertEquals(22, saved.getRemoteServers().get(0).getPort());
    }

    private RemoteServerConfig localNode(String deployDir) {
        RemoteServerConfig node = new RemoteServerConfig();
        node.setServerId("local-1");
        node.setNodeType(DeployNodeType.LOCAL);
        node.setRemoteDeployDir(deployDir);
        return node;
    }

    private ProjectRequest request(RemoteServerConfig node) {
        ProjectRequest request = new ProjectRequest();
        request.setProjectId("demo-app");
        request.setName("示例应用");
        request.setBuildTool(BuildTool.MAVEN);
        request.setRemoteServers(List.of(node));
        return request;
    }
}