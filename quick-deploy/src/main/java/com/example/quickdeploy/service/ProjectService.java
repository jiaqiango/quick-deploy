package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.SshAuthType;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class ProjectService {

    private final WorkspaceRepository workspaceRepository;

    public ProjectService(WorkspaceRepository workspaceRepository) {
        this.workspaceRepository = workspaceRepository;
    }

    public ProjectConfig saveOrUpdateProject(ProjectRequest request) {
        validateRemoteServers(request.getRemoteServers());

        ProjectConfig config = workspaceRepository.findProject(request.getProjectId())
                .orElseGet(() -> {
                    ProjectConfig created = new ProjectConfig();
                    created.setProjectId(request.getProjectId());
                    created.setCreatedAt(LocalDateTime.now());
                    return created;
                });

        config.setName(request.getName());
        config.setBuildTool(request.getBuildTool() != null ? request.getBuildTool() : BuildTool.MAVEN);
        if (StringUtils.hasText(request.getBuildArgs())) {
            config.setBuildArgs(request.getBuildArgs().trim());
        } else if (config.getBuildTool() == BuildTool.STATIC) {
            config.setBuildArgs("");
        } else {
            config.setBuildArgs(config.getBuildTool() == BuildTool.MAVEN
                    ? "clean package -DskipTests"
                    : "clean build -x test");
        }
        config.setOfflineBuild(Boolean.TRUE.equals(request.getOfflineBuild()));
        config.setMavenSettingsPath(request.getMavenSettingsPath());
        config.setJdkHome(request.getJdkHome());
        config.setSubModulePath(request.getSubModulePath());
        config.setArtifactRelPath(request.getArtifactRelPath());
        if (request.getJvmOpts() != null) {
            config.setJvmOpts(request.getJvmOpts().trim());
        }
        if (request.getAppArgs() != null) {
            config.setAppArgs(request.getAppArgs().trim());
        }
        config.setHealthCheckUrl(request.getHealthCheckUrl());
        config.setRemoteServers(request.getRemoteServers());
        config.setUpdatedAt(LocalDateTime.now());

        workspaceRepository.saveProject(config);
        return config;
    }

    private void validateRemoteServers(List<RemoteServerConfig> servers) {
        if (servers == null || servers.isEmpty()) {
            throw new BusinessException(400, "At least one remote SSH/SFTP server must be configured");
        }
        for (int i = 0; i < servers.size(); i++) {
            RemoteServerConfig server = servers.get(i);
            if (!StringUtils.hasText(server.getServerId())) {
                server.setServerId("node-" + (i + 1));
            }
            if (!StringUtils.hasText(server.getRemoteJavaBin())) {
                server.setRemoteJavaBin("java");
            }
            if (server.getPort() <= 0 || server.getPort() > 65535) {
                server.setPort(22);
            }
            if (server.getAuthType() == SshAuthType.PRIVATE_KEY) {
                if (!StringUtils.hasText(server.getPrivateKeyPath())) {
                    throw new BusinessException(400,
                            "privateKeyPath is required when authType=PRIVATE_KEY for server [" + server.getServerId() + "]");
                }
            } else {
                server.setAuthType(SshAuthType.PASSWORD);
                if (!StringUtils.hasText(server.getPassword())) {
                    throw new BusinessException(400,
                            "password is required when authType=PASSWORD for server [" + server.getServerId() + "]");
                }
            }
        }
    }

    public ProjectConfig getProject(String projectId) {
        return workspaceRepository.getProjectOrThrow(projectId);
    }

    public List<ProjectConfig> listProjects() {
        return workspaceRepository.listProjects();
    }
}
