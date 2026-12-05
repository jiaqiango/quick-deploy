package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.SshAuthType;
import com.example.quickdeploy.model.DeploymentMode;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.example.quickdeploy.util.SshRemoteClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Service
public class ProjectService {

    /** 本地节点禁止直接部署到这些系统目录，避免静态包替换时误删系统文件 */
    private static final Set<String> UNSAFE_LOCAL_DIRS = Set.of(
            "/", "/bin", "/boot", "/dev", "/etc", "/lib", "/lib64", "/opt", "/proc",
            "/root", "/run", "/sbin", "/srv", "/sys", "/tmp", "/usr", "/var", "/home");

    private final WorkspaceRepository workspaceRepository;

    public ProjectService(WorkspaceRepository workspaceRepository) {
        this.workspaceRepository = workspaceRepository;
    }

    public ProjectConfig saveOrUpdateProject(ProjectRequest request) {
        validateRemoteServers(request.getRemoteServers());
        validatePluginConfiguration(request);
        return workspaceRepository.updateProject(request.getProjectId(), config -> {
            config.setDeploymentMode(request.getDeploymentMode());
            config.setConsoleSelfUpdate(request.isConsoleSelfUpdate());
            config.setReadinessPath(request.getReadinessPath());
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
        });
    }

    private void validatePluginConfiguration(ProjectRequest request) {
        if (request.isConsoleSelfUpdate()) {
            if (request.getDeploymentMode() != DeploymentMode.REMOTE_PLUGIN
                    || request.getBuildTool() == BuildTool.STATIC || request.getRemoteServers().size() != 1
                    || !request.getRemoteServers().get(0).isLocal()) {
                throw new BusinessException(400, "Console self-update requires REMOTE_PLUGIN and one LOCAL Java node");
            }
            String path = request.getReadinessPath();
            if (!StringUtils.hasText(path)) {
                request.setReadinessPath("/internal/self-update/ready");
            } else if (!"/internal/self-update/ready".equals(path)) {
                throw new BusinessException(400, "Console self-update readinessPath must be /internal/self-update/ready");
            }
        }
        if (request.getDeploymentMode() != DeploymentMode.REMOTE_PLUGIN) return;
        if (request.getBuildTool() != BuildTool.STATIC) {
            String path = request.getReadinessPath();
            if (path == null || !path.startsWith("/") || path.startsWith("//")
                    || path.contains("#") || path.chars().anyMatch(Character::isWhitespace)) {
                throw new BusinessException(400, "Plugin Java deployment requires readinessPath, e.g. /actuator/health/readiness");
            }
        }
        Set<String> ids = new java.util.HashSet<>();
        for (RemoteServerConfig server : request.getRemoteServers()) {
            if (!ids.add(server.getServerId())) throw new BusinessException(400, "Duplicate serverId: " + server.getServerId());
            if (server.getEntryPort() == null || server.getEntryPort() < 1024 || server.getEntryPort() > 65535) {
                throw new BusinessException(400, "Plugin entryPort must be between 1024 and 65535 for " + server.getServerId());
            }
            if (StringUtils.hasText(server.getCustomRestartCommand()) || StringUtils.hasText(server.getCustomStopCommand())) {
                throw new BusinessException(400, "Plugin mode does not run customRestartCommand/customStopCommand");
            }
            if (!StringUtils.hasText(server.getPluginJavaBin())) server.setPluginJavaBin("java");
            for (String address : server.getTrustedProxyAddresses()) {
                boolean ipv4 = address != null && address.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
                boolean ipv6 = address != null && address.contains(":") && address.matches("[0-9A-Fa-f:]+(?:%[0-9]+)?");
                try {
                    if (!ipv4 && !ipv6) throw new IllegalArgumentException();
                    if (ipv4) for (String octet : address.split("\\.")) {
                        if (Integer.parseInt(octet) > 255) throw new IllegalArgumentException();
                    }
                    java.net.InetAddress.getByName(address);
                } catch (Exception e) {
                    throw new BusinessException(400, "trustedProxyAddresses requires IP literals: " + address);
                }
            }
            String dir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
            if (!dir.startsWith("/") || UNSAFE_LOCAL_DIRS.contains(dir) || dir.contains("/../") || dir.endsWith("/..")) {
                throw new BusinessException(400, "Plugin deployment requires a dedicated absolute remoteDeployDir");
            }
        }
    }

    private void validateRemoteServers(List<RemoteServerConfig> servers) {
        if (servers == null || servers.isEmpty()) {
            throw new BusinessException(400, "At least one deploy target node (SSH or LOCAL) must be configured");
        }
        for (int i = 0; i < servers.size(); i++) {
            RemoteServerConfig server = servers.get(i);
            if (!StringUtils.hasText(server.getServerId())) {
                server.setServerId("node-" + (i + 1));
            }
            if (!StringUtils.hasText(server.getRemoteJavaBin())) {
                server.setRemoteJavaBin("java");
            }
            if (server.isLocal()) {
                normalizeLocalNode(server);
                continue;
            }
            if (!StringUtils.hasText(server.getHost())) {
                throw new BusinessException(400,
                        "host is required for SSH server [" + server.getServerId() + "]");
            }
            if (!StringUtils.hasText(server.getUsername())) {
                throw new BusinessException(400,
                        "username is required for SSH server [" + server.getServerId() + "]");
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

    /**
     * 本地节点：无需 SSH 凭据，部署目录必须是本机绝对路径且不能是系统目录
     */
    private void normalizeLocalNode(RemoteServerConfig server) {
        if (CommandUtils.isWindows()) {
            throw new BusinessException(400,
                    "本地节点部署依赖 bash，仅支持 Linux / macOS / WSL；Windows 上的服务请改用 SSH 远程节点");
        }
        String deployDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
        if (!deployDir.startsWith("/")) {
            throw new BusinessException(400,
                    "本地节点 [" + server.getServerId() + "] 的 remoteDeployDir 必须是本机绝对路径: " + deployDir);
        }
        if (UNSAFE_LOCAL_DIRS.contains(deployDir)) {
            throw new BusinessException(400,
                    "本地节点 [" + server.getServerId() + "] 的 remoteDeployDir 不能是系统目录: " + deployDir);
        }
        server.setRemoteDeployDir(deployDir);
        server.setHost("localhost");
        server.setUsername(System.getProperty("user.name", "local"));
        server.setPort(0);
        server.setAuthType(SshAuthType.PASSWORD);
        server.setPassword(null);
        server.setPrivateKeyPath(null);
        server.setPrivateKeyPassphrase(null);
    }

    public ProjectConfig getProject(String projectId) {
        return workspaceRepository.getProjectOrThrow(projectId);
    }

    public List<ProjectConfig> listProjects() {
        return workspaceRepository.listProjects();
    }
}
