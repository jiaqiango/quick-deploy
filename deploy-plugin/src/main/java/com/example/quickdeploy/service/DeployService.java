package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.AppStatus;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.BuildStatus;
import com.example.quickdeploy.model.BuildTool;
import com.example.quickdeploy.model.NodeRuntimeStatus;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RemoteServerConfig;
import com.example.quickdeploy.model.RuntimeLogFile;
import com.example.quickdeploy.model.RuntimeStatusInfo;
import com.example.quickdeploy.model.ShellExecResult;
import com.example.quickdeploy.model.DeploymentMode;
import com.example.quickdeploy.model.DeploymentRecord;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.model.dto.ShellExecRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.example.quickdeploy.util.LocalNodeClient;
import com.example.quickdeploy.util.NodeClient;
import com.example.quickdeploy.util.SshNodeClient;
import com.example.quickdeploy.util.SshRemoteClient;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Service
public class DeployService {

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);
    private static final int MAX_SHELL_COMMAND_LENGTH = 65_536;
    private static final int MIN_SHELL_TIMEOUT_SECONDS = 5;
    private static final int MAX_SHELL_TIMEOUT_SECONDS = 600;
    private static final int MAX_SHELL_OUTPUT_CHARS = 512 * 1024;
    private static final String TRUNCATED_PREFIX = "... [output truncated, showing last 512 KB] ...\n";

    private final WorkspaceRepository workspaceRepository;
    private final DeployProperties properties;
    private final RemotePluginDeploymentPlugin remotePlugin;
    private final DeploymentPlugin restartPlugin;
    private final ConcurrentHashMap<String, ReentrantLock> deploymentLocks = new ConcurrentHashMap<>();

    public DeployService(WorkspaceRepository workspaceRepository, DeployProperties properties) {
        this.workspaceRepository = workspaceRepository;
        this.properties = properties;
        this.remotePlugin = new RemotePluginDeploymentPlugin(workspaceRepository, properties);
        this.restartPlugin = new RestartDeploymentPlugin();
    }

    /**
     * 打开目标节点执行通道：LOCAL 走本机 bash + 文件复制，其余走 SSH/SFTP
     */
    private NodeClient openNode(RemoteServerConfig server) {
        if (server.isLocal()) {
            return new LocalNodeClient();
        }
        return new SshNodeClient(
                SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs()),
                server, properties.getSshConnectTimeoutMs());
    }

    /**
     * 将编译产物投放到目标节点（远程 SFTP 或本机复制），并执行部署/优雅重启
     */
    public RuntimeStatusInfo deploy(String projectId, DeployRequest request) {
        return guarded(projectId, () -> deployInternal(projectId, request));
    }

    private RuntimeStatusInfo deployInternal(String projectId, DeployRequest request) {
        ProjectConfig project = workspaceRepository.getWritableProject(projectId);
        DeployRequest req = request != null ? request : new DeployRequest();

        String targetBuildId = StringUtils.hasText(req.getBuildId())
                ? req.getBuildId().trim()
                : project.getLatestBuildId();

        if (!StringUtils.hasText(targetBuildId)) {
            throw new BusinessException(400,
                    "No buildId specified and project [" + projectId + "] has no successful build yet. Please run build first.");
        }
        if (!targetBuildId.matches("[A-Za-z0-9_-]{1,100}")) throw new BusinessException(400, "Invalid buildId");

        BuildRecord buildRecord = workspaceRepository.getBuildRecordOrThrow(projectId, targetBuildId);
        if (buildRecord.getStatus() != BuildStatus.SUCCESS) {
            throw new BusinessException(400,
                    "Build [" + targetBuildId + "] is not in SUCCESS state (current: " + buildRecord.getStatus() + ")");
        }

        if (!StringUtils.hasText(buildRecord.getArtifactPath())) {
            throw new BusinessException(500, "Build [" + targetBuildId + "] has no artifactPath recorded");
        }

        Path localArtifact = Path.of(buildRecord.getArtifactPath());
        if (!Files.isRegularFile(localArtifact)) {
            throw new BusinessException(404, "Compiled artifact file does not exist on build server: " + localArtifact);
        }

        List<RemoteServerConfig> targetServers = selectTargetServers(project, req.getServerId());
        String jvmOpts = StringUtils.hasText(req.getCustomJvmOpts()) ? req.getCustomJvmOpts() : project.getJvmOpts();
        String customAppArgs = req.getCustomAppArgs();
        // 在任何节点开始部署前校验本次部署用到的启动参数。
        CommandUtils.parseSafeArgs(jvmOpts);
        targetServers.forEach(server -> CommandUtils.parseSafeArgs(resolveAppArgs(project, server, customAppArgs)));

        List<NodeRuntimeStatus> nodeStatuses = new ArrayList<>();
        try {
            for (RemoteServerConfig server : targetServers) {
                DeploymentPlugin plugin = project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN ? remotePlugin : restartPlugin;
                nodeStatuses.add(plugin.deploy(project, server, targetBuildId, localArtifact, jvmOpts,
                        resolveAppArgs(project, server, customAppArgs)));
            }
        } catch (RuntimeException failure) {
            // A later node may fail after earlier nodes switched. Never retain a false cluster-wide version.
            workspaceRepository.updateProject(projectId, latest -> {
                latest.setCurrentDeployedBuildId(null);
                latest.setUpdatedAt(LocalDateTime.now());
            });
            throw failure;
        }

        List<NodeRuntimeStatus> allNodes = targetServers.size() == project.getRemoteServers().size()
                ? nodeStatuses : getStatus(projectId).nodes();
        String confirmedBuild = commonRunningBuild(allNodes);
        workspaceRepository.updateProject(projectId, latest -> {
            latest.setCurrentDeployedBuildId(sameTargets(project, latest) ? confirmedBuild : null);
            latest.setUpdatedAt(LocalDateTime.now());
        });

        return project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN
                ? buildOverallStatus(projectId, confirmedBuild, allNodes)
                : buildOverallStatus(projectId, targetBuildId, nodeStatuses);
    }

    private static String resolveAppArgs(ProjectConfig project, RemoteServerConfig server, String customAppArgs) {
        if (StringUtils.hasText(customAppArgs)) {
            return customAppArgs;
        }
        return server.getAppArgs() != null ? server.getAppArgs() : project.getAppArgs();
    }

    /**
     * STATIC 前端静态包部署：SFTP 上传 dist.zip -> SSH 解压替换远程静态站点目录 -> 可选执行重载命令（如 nginx -s reload）
     */
    private NodeRuntimeStatus deployStaticToSingleRemoteServer(ProjectConfig project,
                                                               RemoteServerConfig server,
                                                               String buildId,
                                                               Path localZipArtifact) {
        String baseDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
        if (baseDir.length() < 4 || "/".equals(baseDir) || "/etc".equals(baseDir) || "/usr".equals(baseDir) || "/var".equals(baseDir)) {
            throw new BusinessException(400, "Unsafe remoteDeployDir for STATIC deployment: " + baseDir);
        }

        String metaDir = baseDir + "/.quickdeploy";
        String remoteReleaseDir = metaDir + "/releases/" + buildId;
        String remoteZipPath = remoteReleaseDir + "/dist.zip";
        String stagingDir = metaDir + "/staging_" + buildId;
        String remoteBuildFile = metaDir + "/current.build";
        String remoteLogFile = metaDir + "/deploy.log";

        try (NodeClient node = openNode(server)) {
            // 1. 投放归档的 dist.zip 到 {remoteDeployDir}/.quickdeploy/releases/{buildId}/dist.zip
            node.upload(localZipArtifact, remoteReleaseDir, "dist.zip");

            // 2. SSH 解压到临时目录并原子更新至 {remoteDeployDir}（自动兼容 unzip / python3 / python / jar 解压）
            String extractAndReplaceScript = String.format(
                    "set -e; " +
                    "mkdir -p '%s' '%s'; " +
                    "rm -rf '%s' && mkdir -p '%s'; " +
                    "if command -v unzip >/dev/null 2>&1; then " +
                    "  unzip -oq '%s' -d '%s'; " +
                    "elif command -v python3 >/dev/null 2>&1; then " +
                    "  python3 -m zipfile -e '%s' '%s'; " +
                    "elif command -v python >/dev/null 2>&1; then " +
                    "  python -m zipfile -e '%s' '%s'; " +
                    "elif command -v jar >/dev/null 2>&1; then " +
                    "  (cd '%s' && jar xf '%s'); " +
                    "else " +
                    "  echo 'ERROR: Neither unzip, python3, python, nor jar is installed on remote server to extract zip'; " +
                    "  exit 1; " +
                    "fi; " +
                    "find '%s' -mindepth 1 -maxdepth 1 ! -name '.quickdeploy' -exec rm -rf {} +; " +
                    "cp -Rf '%s'/. '%s'/; " +
                    "rm -rf '%s'; " +
                    "echo '%s' > '%s'; " +
                    "echo \"[$(date '+%%Y-%%m-%%d %%H:%%M:%%S')] Deployed STATIC build [%s] to [%s]\" >> '%s'",
                    baseDir, metaDir,
                    stagingDir, stagingDir,
                    remoteZipPath, stagingDir,
                    remoteZipPath, stagingDir,
                    remoteZipPath, stagingDir,
                    stagingDir, remoteZipPath,
                    baseDir,
                    stagingDir, baseDir,
                    stagingDir,
                    buildId, remoteBuildFile,
                    buildId, baseDir, remoteLogFile
            );

            log.info("Extracting STATIC archive on [{}], buildId=[{}], targetDir=[{}]",
                    node.describe(), buildId, baseDir);
            SshExecResult extractRes = node.exec(
                    wrapBashLogin(extractAndReplaceScript), properties.getSshCommandTimeoutSeconds());

            if (extractRes.exitCode() != 0) {
                throw new BusinessException(500, String.format(
                        "Failed to extract STATIC zip on node [%s (%s)]:\n%s",
                        server.getServerId(), node.describe(), extractRes.combinedOutput()));
            }

            // 3. 若配置了自定义重启/重载命令（如 nginx -s reload），在目标节点执行
            if (StringUtils.hasText(server.getCustomRestartCommand())) {
                log.info("Executing custom post-deploy command for STATIC project on [{}]: {}",
                        node.describe(), server.getCustomRestartCommand());
                String customCmd = String.format(
                        "source /etc/profile >/dev/null 2>&1 || true; " +
                        "source ~/.bash_profile >/dev/null 2>&1 || true; " +
                        "export DEPLOY_DIR='%s' BUILD_ID='%s'; " +
                        "cd '%s' && %s >> '%s' 2>&1",
                        baseDir, buildId, baseDir, server.getCustomRestartCommand(), remoteLogFile);
                SshExecResult reloadRes = node.exec(
                        wrapBashLogin(customCmd), properties.getSshCommandTimeoutSeconds());
                if (reloadRes.exitCode() != 0) {
                    throw new BusinessException(500, String.format(
                            "Custom reload command failed on node [%s] (exitCode=%d): %s",
                            node.describe(), reloadRes.exitCode(), reloadRes.combinedOutput()));
                }
            }

            return querySingleServerStatus(node, project, server);
        }
    }

    /**
     * 单台远程服务器：SFTP 上传 JAR + SSH 停止旧进程并启动新进程
     */
    private NodeRuntimeStatus deployToSingleRemoteServer(ProjectConfig project,
                                                         RemoteServerConfig server,
                                                         String buildId,
                                                         Path localArtifact,
                                                         String jvmOpts,
                                                         String appArgs) {
        String baseDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
        String artifactFileName = localArtifact.getFileName().toString();
        String remoteReleaseDir = baseDir + "/releases/" + buildId;
        String remoteJarPath = remoteReleaseDir + "/" + artifactFileName;
        String remoteCurrentLink = baseDir + "/" + artifactFileName;
        String remoteRunDir = baseDir + "/run";
        String remotePidFile = remoteRunDir + "/app.pid";
        String remoteBuildFile = remoteRunDir + "/current.build";
        String remoteLogDir = baseDir + "/logs";
        String remoteLogFile = remoteLogDir + "/app.log";

        try (NodeClient node = openNode(server)) {
            // 1. 投放编译产物到 {remoteDeployDir}/releases/{buildId}/{artifactFileName}
            node.upload(localArtifact, remoteReleaseDir, artifactFileName);

            // 2. 初始化 run / logs 目录，并更新顶层软链接 {remoteDeployDir}/{artifactFileName}
            String prepScript = "mkdir -p '" + escapeSingleQuoted(remoteRunDir) + "' '" + escapeSingleQuoted(remoteLogDir)
                    + "' && ln -sf '" + escapeSingleQuoted(remoteJarPath) + "' '" + escapeSingleQuoted(remoteCurrentLink) + "'";
            SshExecResult prepRes = node.exec(prepScript, properties.getSshCommandTimeoutSeconds());
            if (prepRes.exitCode() != 0) {
                throw new BusinessException(500, String.format(
                        "Failed to prepare release directory on node [%s (%s)]: %s",
                        server.getServerId(), node.describe(), prepRes.combinedOutput()));
            }

            // 3. 执行重启（支持自定义重启脚本或内置优雅停机 + nohup 启动）
            if (StringUtils.hasText(server.getCustomRestartCommand())) {
                log.info("Executing custom restart command on [{}]: {}",
                        node.describe(), server.getCustomRestartCommand());
                String appArgsEnv = server.getAppArgs() == null ? "" : " APP_ARGS='" + escapeSingleQuoted(appArgs) + "'";
                String customCmd = String.format(
                        "source /etc/profile >/dev/null 2>&1 || true; " +
                        "source ~/.bash_profile >/dev/null 2>&1 || true; " +
                        "export DEPLOY_DIR='%s' BUILD_ID='%s' JAR_PATH='%s'%s; " +
                        "cd '%s' && %s",
                        escapeSingleQuoted(baseDir),
                        escapeSingleQuoted(buildId),
                        escapeSingleQuoted(remoteJarPath),
                        appArgsEnv,
                        escapeSingleQuoted(baseDir),
                        server.getCustomRestartCommand());
                SshExecResult res = node.exec(
                        wrapBashLogin(customCmd), properties.getSshCommandTimeoutSeconds());
                if (res.exitCode() != 0) {
                    throw new BusinessException(500, String.format(
                            "Custom restart command failed on node [%s] (exitCode=%d): %s",
                            node.describe(), res.exitCode(), res.combinedOutput()));
                }
            } else {
                // 3.1 优雅停止旧进程（优先自定义停机命令，否则按 app.pid 与 releases 目录匹配停止所有旧版本实例）
                stopServerProcess(node, project, server, baseDir, remotePidFile);

                // 3.2 后台启动新进程并记录真实 JVM PID，同时关闭继承 FD 确保执行通道正常返回 EOF
                String startScript = buildStartScript(
                        remoteReleaseDir,
                        remoteLogFile,
                        buildId,
                        server.getRemoteJavaBin(),
                        jvmOpts,
                        remoteJarPath,
                        appArgs,
                        remotePidFile,
                        properties.getStartupVerifySeconds()
                );

                log.info("Starting Java process on [{}], buildId=[{}]", node.describe(), buildId);
                SshExecResult startRes = node.exec(
                        wrapBashLogin(startScript), properties.getSshCommandTimeoutSeconds());

                if (startRes.exitCode() != 0) {
                    throw new BusinessException(500, String.format(
                            "Application failed to start on node [%s (%s)]:\n%s",
                            server.getServerId(), node.describe(), startRes.combinedOutput()));
                }
            }

            // 3.3 仅在进程确认启动成功后更新 current.build
            String markBuildScript = "echo '" + escapeSingleQuoted(buildId) + "' > '" + escapeSingleQuoted(remoteBuildFile) + "'";
            SshExecResult markRes = node.exec(markBuildScript, properties.getSshCommandTimeoutSeconds());
            if (markRes.exitCode() != 0) {
                throw new BusinessException(500, String.format(
                        "Failed to update current.build on node [%s (%s)]: %s",
                        server.getServerId(), node.describe(), markRes.combinedOutput()));
            }

            // 4. 查询最新运行状态并返回
            return querySingleServerStatus(node, project, server);
        }
    }

    /**
     * 停止目标节点上的项目进程（支持全部节点或指定 serverId）
     */
    public RuntimeStatusInfo stop(String projectId, String serverId) {
        return guarded(projectId, () -> stopInternal(projectId, serverId));
    }

    private RuntimeStatusInfo stopInternal(String projectId, String serverId) {
        ProjectConfig project = workspaceRepository.getWritableProject(projectId);
        List<RemoteServerConfig> targetServers = selectTargetServers(project, serverId);
        List<NodeRuntimeStatus> nodeStatuses = new ArrayList<>();

        for (RemoteServerConfig server : targetServers) {
            if (project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN) {
                nodeStatuses.add(remotePlugin.stop(project, server));
                continue;
            }
            String baseDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
            String remotePidFile = baseDir + "/run/app.pid";
            try (NodeClient node = openNode(server)) {
                stopServerProcess(node, project, server, baseDir, remotePidFile);
                nodeStatuses.add(querySingleServerStatus(node, project, server));
            }
        }
        RuntimeStatusInfo result = buildOverallStatus(projectId, project.getCurrentDeployedBuildId(), nodeStatuses);
        if (project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN) reconcilePluginMetadata(project, nodeStatuses);
        return result;
    }

    /**
     * 远程重启项目进程（优先按目标节点当前已部署的 buildId 重启；若未记录或不可用则回退到 currentDeployedBuildId / latestBuildId）
     */
    public RuntimeStatusInfo restart(String projectId, String serverId) {
        return guarded(projectId, () -> restartInternal(projectId, serverId));
    }

    private RuntimeStatusInfo restartInternal(String projectId, String serverId) {
        ProjectConfig project = workspaceRepository.getWritableProject(projectId);
        List<RemoteServerConfig> targetServers = selectTargetServers(project, serverId);
        if (project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN) {
            targetServers.forEach(server -> CommandUtils.parseSafeArgs(resolveAppArgs(project, server, null)));
            // Preserve each node's actual version, including intentional partial rollbacks.
            List<NodeRuntimeStatus> statuses = new ArrayList<>();
            for (RemoteServerConfig server : targetServers) {
                String current = remotePlugin.status(project, server).deployedBuildId();
                if (!StringUtils.hasText(current)) throw new BusinessException(409, "No active plugin release on " + server.getServerId());
                DeployRequest nodeRequest = new DeployRequest();
                nodeRequest.setBuildId(current);
                nodeRequest.setServerId(server.getServerId());
                statuses.addAll(deployInternal(projectId, nodeRequest).nodes());
            }
            return buildOverallStatus(projectId, commonRunningBuild(statuses), statuses);
        }
        String targetBuildId = resolveRestartBuildId(project, targetServers);

        DeployRequest req = new DeployRequest();
        req.setBuildId(targetBuildId);
        req.setServerId(serverId);
        return deploy(projectId, req);
    }

    /**
     * 查询所有目标节点（远程 SSH 或本机）的实时进程状态
     */
    public RuntimeStatusInfo getStatus(String projectId) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        List<NodeRuntimeStatus> nodeStatuses = new ArrayList<>();

        for (RemoteServerConfig server : project.getRemoteServers()) {
            if (project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN) {
                try { nodeStatuses.add(remotePlugin.status(project, server)); }
                catch (Exception e) {
                    nodeStatuses.add(new NodeRuntimeStatus(server.getServerId(), server.getHost(), server.getPort(),
                            AppStatus.FAILED, null, null, null, null, null, null,
                            "Plugin node check failed: " + e.getMessage(), LocalDateTime.now()));
                }
                continue;
            }
            try (NodeClient node = openNode(server)) {
                nodeStatuses.add(querySingleServerStatus(node, project, server));
            } catch (Exception e) {
                String defaultLogPath = project.getBuildTool() == BuildTool.STATIC
                        ? server.getRemoteDeployDir() + "/.quickdeploy/deploy.log"
                        : server.getRemoteDeployDir() + "/logs/app.log";
                nodeStatuses.add(new NodeRuntimeStatus(
                        server.getServerId(),
                        server.getHost(),
                        server.getPort(),
                        AppStatus.FAILED,
                        null,
                        project.getCurrentDeployedBuildId(),
                        null,
                        defaultLogPath,
                        null,
                        null,
                        "Node check failed: " + e.getMessage(),
                        LocalDateTime.now()
                ));
            }
        }
        RuntimeStatusInfo result = buildOverallStatus(projectId, project.getCurrentDeployedBuildId(), nodeStatuses);
        if (project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN && !project.isConsoleSelfUpdate()) {
            reconcilePluginMetadata(project, nodeStatuses);
        }
        return result;
    }

    /**
     * 实时读取目标节点上的运行日志末尾 N 行
     */
    public List<String> tailRuntimeLogs(String projectId, String serverId, int lines) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        List<RemoteServerConfig> servers = selectTargetServers(project, serverId);
        RemoteServerConfig targetServer = servers.get(0);

        String baseDir = SshRemoteClient.normalizeRemotePath(targetServer.getRemoteDeployDir());
        String remoteLogFile = project.getBuildTool() == BuildTool.STATIC
                ? baseDir + "/.quickdeploy/deploy.log"
                : baseDir + "/logs/app.log";
        if (project.getDeploymentMode() == DeploymentMode.REMOTE_PLUGIN) {
            remoteLogFile = remotePlugin.status(project, targetServer).remoteLogPath();
            if (!StringUtils.hasText(remoteLogFile)) return Collections.emptyList();
        }
        int safeLines = Math.max(1, Math.min(lines, 5000));

        try (NodeClient node = openNode(targetServer)) {
            String cmd = "if [ -f " + RemotePluginDeploymentPlugin.q(remoteLogFile) + " ]; then tail -n " + safeLines
                    + " " + RemotePluginDeploymentPlugin.q(remoteLogFile) + "; else echo 'Log file not found'; fi";
            SshExecResult result = node.exec(cmd, properties.getSshCommandTimeoutSeconds());
            if (!StringUtils.hasText(result.stdout())) {
                return Collections.emptyList();
            }
            return Arrays.asList(result.stdout().split("\\r?\\n"));
        }
    }

    public List<RuntimeLogFile> listRuntimeLogFiles(String projectId, String serverId) throws IOException {
        RemoteServerConfig server = selectLogFileServer(projectId, serverId);
        try (NodeClient node = openNode(server)) {
            return node.listLogFiles(runtimeLogDirectory(server), properties.getSshCommandTimeoutSeconds()).stream()
                    .sorted(Comparator.comparing(RuntimeLogFile::modifiedAt).reversed().thenComparing(RuntimeLogFile::path))
                    .toList();
        }
    }

    public void downloadRuntimeLogFile(String projectId, String serverId, String path, OutputStream output) throws IOException {
        RemoteServerConfig server = selectLogFileServer(projectId, serverId);
        try (NodeClient node = openNode(server)) {
            node.downloadLogFile(runtimeLogDirectory(server), path, output, properties.getSshCommandTimeoutSeconds());
        }
    }

    private RemoteServerConfig selectLogFileServer(String projectId, String serverId) {
        if (!StringUtils.hasText(serverId)) {
            throw new BusinessException(400, "请选择部署节点");
        }
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        return selectTargetServers(project, null).stream()
                .filter(node -> serverId.equals(node.getServerId()))
                .findFirst().orElseGet(() -> selectTargetServers(project, serverId).get(0));
    }

    private String runtimeLogDirectory(RemoteServerConfig server) {
        return SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir()) + "/logs";
    }

    private void stopRemoteProcess(NodeClient node,
                                   RemoteServerConfig server,
                                   String remotePidFile,
                                   String fallbackMatchPattern) {
        long stopTimeout = Math.max(1, properties.getStopTimeoutSeconds());
        String stopScript = buildStopScript(remotePidFile, fallbackMatchPattern, stopTimeout, server.isLocal());
        log.info("Stopping existing process on [{}]", node.describe());
        SshExecResult stopRes = node.exec(wrapBashLogin(stopScript), properties.getSshCommandTimeoutSeconds());
        if (stopRes.exitCode() != 0) {
            log.warn("Stop process script exited with code {} on [{}]: {}",
                    stopRes.exitCode(), node.describe(), stopRes.combinedOutput());
        }
    }

    private NodeRuntimeStatus querySingleServerStatus(NodeClient node,
                                                      ProjectConfig project,
                                                      RemoteServerConfig server) {
        String baseDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());

        // STATIC 前端静态项目状态检查
        if (project.getBuildTool() == BuildTool.STATIC) {
            String remoteBuildFile = baseDir + "/.quickdeploy/current.build";
            String remoteLogFile = baseDir + "/.quickdeploy/deploy.log";
            String staticStatusScript = String.format(
                    "BUILD_ID=$(cat '%s' 2>/dev/null | tr -d '[:space:]'); " +
                    "if [ -d '%s' ]; then " +
                    "  FILE_COUNT=$(find '%s' -maxdepth 2 ! -path '*/.quickdeploy*' -type f 2>/dev/null | wc -l | tr -d '[:space:]'); " +
                    "  echo \"DEPLOYED|$BUILD_ID|$FILE_COUNT\"; " +
                    "else " +
                    "  echo \"NOT_DEPLOYED||0\"; " +
                    "fi",
                    remoteBuildFile, baseDir, baseDir
            );
            SshExecResult res = node.exec(
                    wrapBashLogin(staticStatusScript), properties.getSshCommandTimeoutSeconds());
            String line = res.stdout() != null ? res.stdout().trim() : "";
            String[] parts = line.split("\\|", 3);
            String nodeBuildId = parts.length > 1 && StringUtils.hasText(parts[1])
                    ? parts[1]
                    : project.getCurrentDeployedBuildId();
            String fileCount = parts.length > 2 ? parts[2].trim() : "0";
            boolean isDeployed = line.startsWith("DEPLOYED|") && !"0".equals(fileCount);

            return new NodeRuntimeStatus(
                    server.getServerId(),
                    server.getHost(),
                    server.getPort(),
                    isDeployed ? AppStatus.RUNNING : AppStatus.STOPPED,
                    null,
                    nodeBuildId,
                    baseDir,
                    remoteLogFile,
                    null,
                    null,
                    isDeployed ? "Static site deployed (files: " + fileCount + ")" : "Static site directory empty or not deployed",
                    LocalDateTime.now()
            );
        }

        String remotePidFile = baseDir + "/run/app.pid";
        String remoteBuildFile = baseDir + "/run/current.build";
        String remoteLogFile = baseDir + "/logs/app.log";

        String statusScript = buildStatusScript(remoteBuildFile, remotePidFile, baseDir, server.isLocal());

        SshExecResult res = node.exec(
                wrapBashLogin(statusScript), properties.getSshCommandTimeoutSeconds());
        String line = res.stdout() != null ? res.stdout().trim() : "";

        if (line.startsWith("RUNNING|")) {
            String[] parts = line.split("\\|", 4);
            Long pid = parseLongSafe(parts.length > 1 ? parts[1] : null);
            String nodeBuildId = parts.length > 2 && StringUtils.hasText(parts[2])
                    ? parts[2]
                    : project.getCurrentDeployedBuildId();
            String psInfo = parts.length > 3 ? parts[3].trim() : "";
            String uptime = null;
            String cmdLine = psInfo;
            int spaceIdx = psInfo.indexOf(' ');
            if (spaceIdx > 0) {
                uptime = psInfo.substring(0, spaceIdx).trim();
                cmdLine = psInfo.substring(spaceIdx + 1).trim();
            }
            return new NodeRuntimeStatus(
                    server.getServerId(),
                    server.getHost(),
                    server.getPort(),
                    AppStatus.RUNNING,
                    pid,
                    nodeBuildId,
                    baseDir + "/releases/" + (nodeBuildId != null ? nodeBuildId : ""),
                    remoteLogFile,
                    uptime,
                    cmdLine,
                    "Process is running on target node",
                    LocalDateTime.now()
            );
        }

        String[] parts = line.split("\\|", 4);
        String nodeBuildId = parts.length > 2 && StringUtils.hasText(parts[2])
                ? parts[2]
                : project.getCurrentDeployedBuildId();

        return new NodeRuntimeStatus(
                server.getServerId(),
                server.getHost(),
                server.getPort(),
                AppStatus.STOPPED,
                null,
                nodeBuildId,
                null,
                remoteLogFile,
                null,
                null,
                "Process is not running",
                LocalDateTime.now()
        );
    }

    private void stopServerProcess(NodeClient node,
                                   ProjectConfig project,
                                   RemoteServerConfig server,
                                   String baseDir,
                                   String remotePidFile) {
        if (StringUtils.hasText(server.getCustomStopCommand())) {
            log.info("Executing custom stop command on [{}]: {}", node.describe(), server.getCustomStopCommand());
            SshExecResult res = node.exec(
                    wrapBashLogin(server.getCustomStopCommand()), properties.getSshCommandTimeoutSeconds());
            if (res.exitCode() != 0) {
                log.warn("Custom stop command returned non-zero exitCode={} on node [{}]: {}",
                        res.exitCode(), node.describe(), res.combinedOutput());
            }
        } else if (project.getBuildTool() != BuildTool.STATIC) {
            stopRemoteProcess(node, server, remotePidFile, baseDir + "/releases/");
        }
    }

    private String resolveRestartBuildId(ProjectConfig project, List<RemoteServerConfig> targetServers) {
        String projectId = project.getProjectId();
        String configuredCurrent = project.getCurrentDeployedBuildId();

        // 优先探测目标节点实际记录的 current.build，避免历史部署因超时未更新 currentDeployedBuildId 时重启误推回旧包
        Optional<String> remoteBuildId = resolveRemoteBuildId(project, targetServers);
        if (remoteBuildId.isPresent() && isUsableSuccessBuild(projectId, remoteBuildId.get())) {
            return remoteBuildId.get();
        }

        if (StringUtils.hasText(configuredCurrent) && isUsableSuccessBuild(projectId, configuredCurrent)) {
            return configuredCurrent.trim();
        }

        if (StringUtils.hasText(project.getLatestBuildId())) {
            return project.getLatestBuildId().trim();
        }
        return configuredCurrent;
    }

    private Optional<String> resolveRemoteBuildId(ProjectConfig project, List<RemoteServerConfig> targetServers) {
        Set<String> foundIds = new LinkedHashSet<>();
        for (RemoteServerConfig server : targetServers) {
            String baseDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
            String remoteBuildFile = project.getBuildTool() == BuildTool.STATIC
                    ? baseDir + "/.quickdeploy/current.build"
                    : baseDir + "/run/current.build";
            try (NodeClient node = openNode(server)) {
                String cmd = "cat '" + escapeSingleQuoted(remoteBuildFile) + "' 2>/dev/null | tr -d '[:space:]'";
                SshExecResult res = node.exec(cmd, properties.getSshCommandTimeoutSeconds());
                if (res.exitCode() == 0 && StringUtils.hasText(res.stdout())) {
                    foundIds.add(res.stdout().trim());
                }
            } catch (Exception e) {
                log.debug("Failed to probe current.build on node [{}]: {}",
                        server.isLocal() ? "local" : server.getHost(), e.getMessage());
            }
        }
        if (foundIds.size() == 1) {
            return Optional.of(foundIds.iterator().next());
        }
        return Optional.empty();
    }

    private boolean isUsableSuccessBuild(String projectId, String buildId) {
        if (!StringUtils.hasText(buildId)) {
            return false;
        }
        return workspaceRepository.findBuildRecord(projectId, buildId.trim())
                .filter(r -> r.getStatus() == BuildStatus.SUCCESS)
                .filter(r -> StringUtils.hasText(r.getArtifactPath()))
                .map(r -> Files.isRegularFile(Path.of(r.getArtifactPath())))
                .orElse(false);
    }

    /**
     * 生成远程启动脚本：拆分命令链以直接后台运行 JVM 并记录真实 PID，且关闭继承的文件描述符避免阻塞 SSH EOF
     */
    static String buildStartScript(String remoteReleaseDir,
                                   String remoteLogFile,
                                   String buildId,
                                   String javaBin,
                                   String jvmOpts,
                                   String remoteJarPath,
                                   String appArgs,
                                   String remotePidFile,
                                   long verifySeconds) {
        String releaseDirEsc = escapeSingleQuoted(remoteReleaseDir);
        String logFileEsc = escapeSingleQuoted(remoteLogFile);
        String buildIdEsc = escapeSingleQuoted(buildId);
        String jarPathEsc = escapeSingleQuoted(remoteJarPath);
        String pidFileEsc = escapeSingleQuoted(remotePidFile);
        String safeJavaBin = StringUtils.hasText(javaBin) ? javaBin.trim() : "java";
        String safeJvmOpts = jvmOpts != null ? jvmOpts.trim() : "";
        String safeAppArgs = appArgs != null ? appArgs.trim() : "";
        long waitSec = Math.max(1, verifySeconds);

        StringBuilder javaCmd = new StringBuilder();
        javaCmd.append("exec nohup ").append(safeJavaBin);
        if (StringUtils.hasText(safeJvmOpts)) {
            javaCmd.append(" ").append(safeJvmOpts);
        }
        javaCmd.append(" -jar '").append(jarPathEsc).append("'");
        if (StringUtils.hasText(safeAppArgs)) {
            javaCmd.append(" ").append(safeAppArgs);
        }
        javaCmd.append(" </dev/null >>'").append(logFileEsc).append("' 2>&1");

        return "source /etc/profile >/dev/null 2>&1 || true; "
                + "source ~/.bash_profile >/dev/null 2>&1 || true; "
                + "cd '" + releaseDirEsc + "' || exit 1; "
                + "echo '========================================================================' >> '" + logFileEsc + "'; "
                + "echo \"[$(date '+%Y-%m-%d %H:%M:%S')] Deploying build [" + buildIdEsc + "] on host [$(hostname)]\" >> '" + logFileEsc + "'; "
                + "(for fd in /proc/self/fd/*; do fd=${fd##*/}; [ \"$fd\" -gt 2 ] 2>/dev/null && eval \"exec ${fd}>&-\" 2>/dev/null || true; done; "
                + javaCmd
                + ") </dev/null >>'" + logFileEsc + "' 2>&1 & "
                + "NEW_PID=$!; "
                + "echo \"$NEW_PID\" > '" + pidFileEsc + "'; "
                + "sleep " + waitSec + "; "
                + "if ! kill -0 \"$NEW_PID\" 2>/dev/null; then "
                + "echo 'PROCESS_EXITED_EARLY'; "
                + "tail -n 30 '" + logFileEsc + "'; "
                + "exit 1; "
                + "fi; "
                + "echo \"STARTED_PID=$NEW_PID\"";
    }

    /**
     * 生成远程停机脚本：同时停止 app.pid 与 releases 目录下匹配到的所有遗留进程
     */
    static String buildStopScript(String remotePidFile, String fallbackMatchPattern, long stopTimeoutSeconds,
                                  boolean localNode) {
        String pidFileEsc = escapeSingleQuoted(remotePidFile);
        long timeout = Math.max(1, stopTimeoutSeconds);
        String lookup = buildProcessLookupPipeline(fallbackMatchPattern, localNode);
        // 本机节点的父进程就是 Quick-Deploy 自己，被监控的应用可能正是它（自更新场景），不能排除
        String parentGuard = localNode ? "" : " && [ \"$PID_VAL\" != \"$PPID\" ]";
        StringBuilder sb = new StringBuilder();
        sb.append("PIDS=''; ");
        sb.append("if [ -f '").append(pidFileEsc).append("' ]; then ");
        sb.append("PID_VAL=$(cat '").append(pidFileEsc).append("' 2>/dev/null | tr -d '[:space:]'); ");
        sb.append("if [ -n \"$PID_VAL\" ] && [ \"$PID_VAL\" != \"$$\" ]").append(parentGuard)
                .append(" && kill -0 \"$PID_VAL\" 2>/dev/null; then ");
        sb.append("PIDS=\"$PID_VAL\"; ");
        sb.append("fi; ");
        sb.append("fi; ");
        if (StringUtils.hasText(lookup)) {
            sb.append("MATCHED=$(").append(lookup).append("); ");
            sb.append("for MPID in $MATCHED; do ");
            sb.append("case \" $PIDS \" in *\" $MPID \"*) ;; *) PIDS=\"$PIDS $MPID\";; esac; ");
            sb.append("done; ");
        }
        sb.append("for TPID in $PIDS; do ");
        sb.append("if kill -0 \"$TPID\" 2>/dev/null; then kill -15 \"$TPID\" 2>/dev/null || true; fi; ");
        sb.append("done; ");
        sb.append("if [ -n \"$PIDS\" ]; then ");
        sb.append("for i in $(seq 1 ").append(timeout).append("); do ");
        sb.append("STILL_ALIVE=0; ");
        sb.append("for TPID in $PIDS; do ");
        sb.append("if kill -0 \"$TPID\" 2>/dev/null; then STILL_ALIVE=1; break; fi; ");
        sb.append("done; ");
        sb.append("if [ \"$STILL_ALIVE\" -eq 0 ]; then break; fi; ");
        sb.append("sleep 1; ");
        sb.append("done; ");
        sb.append("for TPID in $PIDS; do ");
        sb.append("if kill -0 \"$TPID\" 2>/dev/null; then kill -9 \"$TPID\" 2>/dev/null || true; fi; ");
        sb.append("done; ");
        sb.append("fi; ");
        sb.append("rm -f '").append(pidFileEsc).append("'");
        return sb.toString();
    }

    /**
     * 生成状态探测脚本：先校验 app.pid，失效时通过防自匹配进程扫描兜底查找。
     * localNode=true 时不排除父进程——本机执行时父进程就是 Quick-Deploy 自身，
     * 而自更新场景下被监控的应用正是它，排除会导致状态误判为 STOPPED。
     */
    static String buildStatusScript(String remoteBuildFile, String remotePidFile, String baseDir, boolean localNode) {
        String buildFileEsc = escapeSingleQuoted(remoteBuildFile);
        String pidFileEsc = escapeSingleQuoted(remotePidFile);
        String lookup = buildProcessLookupPipeline(baseDir + "/releases/", localNode);
        String parentGuard = localNode ? "" : " || [ \"$PID\" = \"$PPID\" ]";
        return "BUILD_ID=$(cat '" + buildFileEsc + "' 2>/dev/null | tr -d '[:space:]'); "
                + "PID=''; "
                + "if [ -f '" + pidFileEsc + "' ]; then PID=$(cat '" + pidFileEsc + "' 2>/dev/null | tr -d '[:space:]'); fi; "
                + "if [ -n \"$PID\" ] && { [ \"$PID\" = \"$$\" ]" + parentGuard + " || ! kill -0 \"$PID\" 2>/dev/null; }; then PID=''; fi; "
                + "if [ -z \"$PID\" ]; then "
                + "  PID=$(" + lookup + " | head -n 1); "
                + "fi; "
                + "if [ -n \"$PID\" ] && kill -0 \"$PID\" 2>/dev/null; then "
                + "  PS_INFO=$(ps -p \"$PID\" -o etime=,args= 2>/dev/null | sed 's/^[[:space:]]*//'); "
                + "  echo \"RUNNING|$PID|$BUILD_ID|$PS_INFO\"; "
                + "else "
                + "  echo \"STOPPED||$BUILD_ID|\"; "
                + "fi";
    }

    /**
     * 构建防自匹配的进程查找管道（拆分子串并用 awk 排除当前 bash -lc 包装进程本身）
     */
    static String buildProcessLookupPipeline(String matchPattern, boolean localNode) {
        if (!StringUtils.hasText(matchPattern)) {
            return "";
        }
        String normalized = matchPattern.trim();
        int splitIndex = Math.max(1, normalized.length() / 2);
        String p1 = escapeSingleQuoted(normalized.substring(0, splitIndex).replace("\\", "\\\\"));
        String p2 = escapeSingleQuoted(normalized.substring(splitIndex).replace("\\", "\\\\"));
        String parentVar = localNode ? "" : "-v parent=\"$PPID\" ";
        String parentFilter = localNode ? "" : "$1 != parent && ";
        return "ps -eo pid=,args= 2>/dev/null | awk -v p1='" + p1 + "' -v p2='" + p2 + "' "
                + "-v self=\"$$\" " + parentVar
                + "'BEGIN { pat = p1 p2 } "
                + "$1 != self && " + parentFilter + "index($0, pat) > 0 "
                + "&& $0 !~ /(^|[[:space:]\\/])(ba)?sh[[:space:]]+-lc([[:space:]]|$)/ "
                + "{ print $1 }'";
    }

    static String escapeSingleQuoted(String value) {
        return value == null ? "" : value.replace("'", "'\"'\"'");
    }

    private List<RemoteServerConfig> selectTargetServers(ProjectConfig project, String serverId) {
        List<RemoteServerConfig> servers = project.getRemoteServers();
        if (servers == null || servers.isEmpty()) {
            throw new BusinessException(400,
                    "Project [" + project.getProjectId() + "] has no deploy target nodes configured (SSH or LOCAL).");
        }
        if (!StringUtils.hasText(serverId)) {
            return servers;
        }
        List<RemoteServerConfig> matched = servers.stream()
                .filter(s -> serverId.trim().equalsIgnoreCase(s.getServerId())
                        || serverId.trim().equalsIgnoreCase(s.getHost()))
                .toList();
        if (matched.isEmpty()) {
            throw new BusinessException(404,
                    "Deploy target node [" + serverId + "] not found in project [" + project.getProjectId() + "].");
        }
        return matched;
    }

    private RuntimeStatusInfo buildOverallStatus(String projectId,
                                                 String deployedBuildId,
                                                 List<NodeRuntimeStatus> nodes) {
        boolean anyRunning = nodes.stream().anyMatch(n -> n.status() == AppStatus.RUNNING);
        boolean anyFailed = nodes.stream().anyMatch(n -> n.status() == AppStatus.FAILED);
        boolean allRunning = !nodes.isEmpty() && nodes.stream().allMatch(n -> n.status() == AppStatus.RUNNING);
        String commonBuild = commonRunningBuild(nodes);
        boolean anyStarting = nodes.stream().anyMatch(n -> n.status() == AppStatus.STARTING);
        AppStatus overall = anyStarting && !anyFailed ? AppStatus.STARTING : allRunning ? (commonBuild == null ? AppStatus.DEGRADED : AppStatus.RUNNING)
                : (anyRunning ? AppStatus.DEGRADED : (anyFailed ? AppStatus.FAILED : AppStatus.STOPPED));
        return new RuntimeStatusInfo(projectId, overall, allRunning ? commonBuild : deployedBuildId, nodes, LocalDateTime.now());
    }

    private static String commonRunningBuild(List<NodeRuntimeStatus> nodes) {
        if (nodes.isEmpty() || nodes.stream().anyMatch(n -> n.status() != AppStatus.RUNNING || n.deployedBuildId() == null)) return null;
        String build = nodes.get(0).deployedBuildId();
        return nodes.stream().allMatch(n -> Objects.equals(build, n.deployedBuildId())) ? build : null;
    }

    private static boolean sameTargets(ProjectConfig left, ProjectConfig right) {
        if (left.getDeploymentMode() != right.getDeploymentMode() || left.getRemoteServers().size() != right.getRemoteServers().size()) return false;
        for (int i = 0; i < left.getRemoteServers().size(); i++) {
            RemoteServerConfig a = left.getRemoteServers().get(i), b = right.getRemoteServers().get(i);
            if (!Objects.equals(a.getServerId(), b.getServerId()) || !Objects.equals(a.getRemoteDeployDir(), b.getRemoteDeployDir())
                    || !Objects.equals(a.getHost(), b.getHost()) || !Objects.equals(a.getUsername(), b.getUsername())
                    || a.getPort() != b.getPort() || a.getNodeType() != b.getNodeType()) return false;
        }
        return true;
    }

    private void reconcilePluginMetadata(ProjectConfig snapshot, List<NodeRuntimeStatus> nodes) {
        String confirmed = commonRunningBuild(nodes);
        if (Objects.equals(confirmed, snapshot.getCurrentDeployedBuildId())) return;
        ReentrantLock lock = deploymentLocks.computeIfAbsent(snapshot.getProjectId(), key -> new ReentrantLock());
        if (!lock.tryLock()) return;
        try {
            workspaceRepository.updateProject(snapshot.getProjectId(), latest -> {
                if (sameTargets(snapshot, latest)
                        && Objects.equals(latest.getCurrentDeployedBuildId(), snapshot.getCurrentDeployedBuildId())) {
                    latest.setCurrentDeployedBuildId(confirmed);
                    latest.setUpdatedAt(LocalDateTime.now());
                }
            });
        } finally { lock.unlock(); }
    }

    private <T> T guarded(String projectId, Supplier<T> operation) {
        ReentrantLock lock = deploymentLocks.computeIfAbsent(projectId, key -> new ReentrantLock());
        if (!lock.tryLock()) throw new BusinessException(409, "Another deployment/stop/restart is running for project " + projectId);
        try { return operation.get(); } finally { lock.unlock(); }
    }

    private final class RestartDeploymentPlugin implements DeploymentPlugin {
        @Override public NodeRuntimeStatus deploy(ProjectConfig project, RemoteServerConfig server, String buildId,
                                                   Path artifact, String jvmOpts, String appArgs) {
            return project.getBuildTool() == BuildTool.STATIC
                    ? deployStaticToSingleRemoteServer(project, server, buildId, artifact)
                    : deployToSingleRemoteServer(project, server, buildId, artifact, jvmOpts, appArgs);
        }
    }

    public List<Map<String, Object>> installPlugin(String projectId, String serverId) {
        return guarded(projectId, () -> {
            ProjectConfig project = workspaceRepository.getWritableProject(projectId);
            if (project.getDeploymentMode() != DeploymentMode.REMOTE_PLUGIN) throw new BusinessException(400, "Select REMOTE_PLUGIN deployment mode first");
            return selectTargetServers(project, serverId).stream().map(remotePlugin::install).toList();
        });
    }

    public List<Map<String, Object>> pluginStatus(String projectId, String serverId) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        return selectTargetServers(project, serverId).stream().map(remotePlugin::pluginStatus).toList();
    }

    public List<DeploymentRecord> listDeployments(String projectId) {
        workspaceRepository.getProjectOrThrow(projectId);
        return workspaceRepository.listDeployments(projectId);
    }

    public DeploymentRecord getDeployment(String projectId, String deploymentId) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        DeploymentRecord record = workspaceRepository.getDeployment(projectId, deploymentId);
        if (project.isConsoleSelfUpdate()) {
            return record;
        }
        DeploymentRecord result = remotePlugin.refreshDeployment(project, record);
        if (result.terminal) getStatus(projectId);
        return result;
    }

    /**
     * 在编译机本机或指定项目节点上执行自定义 Shell 命令（用于手动编译、环境排查等）
     */
    public ShellExecResult executeShell(String projectId, ShellExecRequest request) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        if (request == null || !StringUtils.hasText(request.getCommand())) {
            throw new BusinessException(400, "Shell command cannot be blank");
        }
        String command = request.getCommand();
        if (command.length() > MAX_SHELL_COMMAND_LENGTH) {
            throw new BusinessException(400, "Shell command exceeds max length of " + MAX_SHELL_COMMAND_LENGTH + " characters");
        }
        if (command.indexOf('\0') >= 0) {
            throw new BusinessException(400, "Shell command contains invalid NUL character");
        }

        String rawWorkingDir = request.getWorkingDir();
        boolean hasExplicitWorkingDir = StringUtils.hasText(rawWorkingDir);
        String explicitWorkingDir = hasExplicitWorkingDir ? rawWorkingDir.trim() : null;
        if (explicitWorkingDir != null && (explicitWorkingDir.indexOf('\0') >= 0
                || explicitWorkingDir.indexOf('\r') >= 0 || explicitWorkingDir.indexOf('\n') >= 0)) {
            throw new BusinessException(400, "Working directory contains invalid characters");
        }

        long timeoutSeconds;
        if (request.getTimeoutSeconds() != null) {
            int requested = request.getTimeoutSeconds();
            if (requested < MIN_SHELL_TIMEOUT_SECONDS || requested > MAX_SHELL_TIMEOUT_SECONDS) {
                throw new BusinessException(400, "timeoutSeconds must be between "
                        + MIN_SHELL_TIMEOUT_SECONDS + " and " + MAX_SHELL_TIMEOUT_SECONDS);
            }
            timeoutSeconds = requested;
        } else {
            timeoutSeconds = Math.max(MIN_SHELL_TIMEOUT_SECONDS,
                    Math.min(MAX_SHELL_TIMEOUT_SECONDS, properties.getSshCommandTimeoutSeconds()));
        }

        String rawTargetType = request.getTargetType() == null ? "" : request.getTargetType().trim();
        String rawServerId = request.getServerId() == null ? "" : request.getServerId().trim();
        String targetType = rawTargetType.isEmpty()
                ? (rawServerId.isEmpty() ? "BUILD_HOST" : "NODE")
                : rawTargetType.toUpperCase(java.util.Locale.ROOT);
        if (!"BUILD_HOST".equals(targetType) && !"NODE".equals(targetType)) {
            throw new BusinessException(400, "Unsupported targetType: " + request.getTargetType() + " (expected BUILD_HOST or NODE)");
        }

        long startNanos = System.nanoTime();
        String resolvedServerId = null;
        String targetDescription;
        String effectiveWorkingDir;
        SshExecResult execRes;

        if ("BUILD_HOST".equals(targetType)) {
            effectiveWorkingDir = explicitWorkingDir != null
                    ? explicitWorkingDir
                    : resolveBuildHostDefaultDir(projectId);
            String script = buildShellScript(effectiveWorkingDir, true, command);
            try (NodeClient node = new LocalNodeClient()) {
                targetDescription = "build-host (local)";
                log.info("Executing shell on [{}] for project [{}], workdir=[{}]",
                        targetDescription, projectId, effectiveWorkingDir);
                execRes = node.exec(wrapBashLogin(script), timeoutSeconds);
            }
        } else {
            List<RemoteServerConfig> matched = selectTargetServers(project, rawServerId);
            if (rawServerId.isEmpty() && matched.size() > 1) {
                throw new BusinessException(400, "Project has multiple nodes; please specify serverId");
            }
            RemoteServerConfig server = matched.get(0);
            resolvedServerId = server.getServerId();
            effectiveWorkingDir = explicitWorkingDir != null
                    ? explicitWorkingDir
                    : SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
            String script = buildShellScript(effectiveWorkingDir, explicitWorkingDir != null, command);
            try (NodeClient node = openNode(server)) {
                targetDescription = server.getServerId() + " (" + node.describe() + ")";
                log.info("Executing shell on [{}] for project [{}], workdir=[{}]",
                        targetDescription, projectId, effectiveWorkingDir);
                execRes = node.exec(wrapBashLogin(script), timeoutSeconds);
            }
        }

        long durationMillis = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        TruncatedOutput stdout = truncateTail(execRes.stdout());
        TruncatedOutput stderr = truncateTail(execRes.stderr());
        return new ShellExecResult(
                projectId,
                targetType,
                resolvedServerId,
                targetDescription,
                effectiveWorkingDir,
                execRes.exitCode(),
                stdout.text(),
                stderr.text(),
                stdout.truncated() || stderr.truncated(),
                durationMillis,
                LocalDateTime.now()
        );
    }

    private String resolveBuildHostDefaultDir(String projectId) {
        Path srcDir = workspaceRepository.getSourceDir(projectId);
        if (Files.isDirectory(srcDir)) {
            return srcDir.toAbsolutePath().normalize().toString();
        }
        Path projectDir = workspaceRepository.getProjectDir(projectId);
        if (Files.isDirectory(projectDir)) {
            return projectDir.toAbsolutePath().normalize().toString();
        }
        Path root = projectDir.getParent();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new BusinessException(500, "Failed to access workspace root: " + e.getMessage(), e);
        }
        return root.toAbsolutePath().normalize().toString();
    }

    private static String buildShellScript(String workingDir, boolean strictWorkingDir, String command) {
        String escapedDir = escapeSingleQuoted(workingDir);
        String cdLine = strictWorkingDir
                ? "cd '" + escapedDir + "' || exit 1"
                : "if [ -d '" + escapedDir + "' ]; then cd '" + escapedDir + "'; fi";
        return "source /etc/profile >/dev/null 2>&1 || true\n"
                + "source ~/.bash_profile >/dev/null 2>&1 || true\n"
                + cdLine + "\n"
                + command;
    }

    private record TruncatedOutput(String text, boolean truncated) {}

    private static TruncatedOutput truncateTail(String raw) {
        String text = raw == null ? "" : raw;
        if (text.length() <= MAX_SHELL_OUTPUT_CHARS) {
            return new TruncatedOutput(text, false);
        }
        String tail = text.substring(text.length() - MAX_SHELL_OUTPUT_CHARS);
        return new TruncatedOutput(TRUNCATED_PREFIX + tail, true);
    }

    private String wrapBashLogin(String script) {
        String escaped = script.replace("'", "'\"'\"'");
        return "bash -lc '" + escaped + "'";
    }

    private Long parseLongSafe(String val) {
        if (!StringUtils.hasText(val)) {
            return null;
        }
        try {
            return Long.parseLong(val.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
