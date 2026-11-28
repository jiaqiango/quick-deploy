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
import com.example.quickdeploy.model.RuntimeStatusInfo;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.util.CommandUtils;
import com.example.quickdeploy.util.SshRemoteClient;
import com.example.quickdeploy.util.SshRemoteClient.SshExecResult;
import com.jcraft.jsch.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class DeployService {

    private static final Logger log = LoggerFactory.getLogger(DeployService.class);

    private final WorkspaceRepository workspaceRepository;
    private final DeployProperties properties;

    public DeployService(WorkspaceRepository workspaceRepository, DeployProperties properties) {
        this.workspaceRepository = workspaceRepository;
        this.properties = properties;
    }

    /**
     * 通过 SFTP 上传编译产物至远程目标服务器，并通过 SSH 远程执行部署/优雅重启
     */
    public synchronized RuntimeStatusInfo deploy(String projectId, DeployRequest request) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        DeployRequest req = request != null ? request : new DeployRequest();

        String targetBuildId = StringUtils.hasText(req.getBuildId())
                ? req.getBuildId().trim()
                : project.getLatestBuildId();

        if (!StringUtils.hasText(targetBuildId)) {
            throw new BusinessException(400,
                    "No buildId specified and project [" + projectId + "] has no successful build yet. Please run build first.");
        }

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
        String appArgs = StringUtils.hasText(req.getCustomAppArgs()) ? req.getCustomAppArgs() : project.getAppArgs();
        // 校验参数中不含危险注入字符
        CommandUtils.parseSafeArgs(jvmOpts);
        CommandUtils.parseSafeArgs(appArgs);

        List<NodeRuntimeStatus> nodeStatuses = new ArrayList<>();
        for (RemoteServerConfig server : targetServers) {
            NodeRuntimeStatus nodeStatus;
            if (project.getBuildTool() == BuildTool.STATIC) {
                nodeStatus = deployStaticToSingleRemoteServer(project, server, targetBuildId, localArtifact);
            } else {
                nodeStatus = deployToSingleRemoteServer(
                        project, server, targetBuildId, localArtifact, jvmOpts, appArgs);
            }
            nodeStatuses.add(nodeStatus);
        }

        project.setCurrentDeployedBuildId(targetBuildId);
        project.setUpdatedAt(LocalDateTime.now());
        workspaceRepository.saveProject(project);

        return buildOverallStatus(projectId, targetBuildId, nodeStatuses);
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

        Session session = null;
        try {
            session = SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs());

            // 1. SFTP 上传归档的 dist.zip 到远程 {remoteDeployDir}/.quickdeploy/releases/{buildId}/dist.zip
            SshRemoteClient.uploadFileViaSftp(
                    session, localZipArtifact, remoteReleaseDir, "dist.zip", properties.getSshConnectTimeoutMs());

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

            log.info("Extracting STATIC archive via SSH on [{}@{}], buildId=[{}], targetDir=[{}]",
                    server.getUsername(), server.getHost(), buildId, baseDir);
            SshExecResult extractRes = SshRemoteClient.execCommand(
                    session, wrapBashLogin(extractAndReplaceScript), properties.getSshCommandTimeoutSeconds());

            if (extractRes.exitCode() != 0) {
                throw new BusinessException(500, String.format(
                        "Failed to extract STATIC zip on server [%s (%s)]:\n%s",
                        server.getServerId(), server.getHost(), extractRes.combinedOutput()));
            }

            // 3. 若配置了自定义重启/重载命令（如 nginx -s reload），通过 SSH 执行
            if (StringUtils.hasText(server.getCustomRestartCommand())) {
                log.info("Executing custom SSH post-deploy command for STATIC project on [{}@{}]: {}",
                        server.getUsername(), server.getHost(), server.getCustomRestartCommand());
                String customCmd = String.format(
                        "source /etc/profile >/dev/null 2>&1 || true; " +
                        "source ~/.bash_profile >/dev/null 2>&1 || true; " +
                        "export DEPLOY_DIR='%s' BUILD_ID='%s'; " +
                        "cd '%s' && %s >> '%s' 2>&1",
                        baseDir, buildId, baseDir, server.getCustomRestartCommand(), remoteLogFile);
                SshExecResult reloadRes = SshRemoteClient.execCommand(
                        session, wrapBashLogin(customCmd), properties.getSshCommandTimeoutSeconds());
                if (reloadRes.exitCode() != 0) {
                    throw new BusinessException(500, String.format(
                            "Custom reload command failed on server [%s] (exitCode=%d): %s",
                            server.getHost(), reloadRes.exitCode(), reloadRes.combinedOutput()));
                }
            }

            return querySingleServerStatus(session, project, server);
        } finally {
            if (session != null && session.isConnected()) {
                session.disconnect();
            }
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

        Session session = null;
        try {
            session = SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs());

            // 1. 通过 SFTP 上传编译产物到远程 {remoteDeployDir}/releases/{buildId}/{artifactFileName}
            SshRemoteClient.uploadFileViaSftp(
                    session, localArtifact, remoteReleaseDir, artifactFileName, properties.getSshConnectTimeoutMs());

            // 2. 初始化远程 run / logs 目录，并更新顶层软链接 {remoteDeployDir}/{artifactFileName}
            String prepScript = "mkdir -p '" + escapeSingleQuoted(remoteRunDir) + "' '" + escapeSingleQuoted(remoteLogDir)
                    + "' && ln -sf '" + escapeSingleQuoted(remoteJarPath) + "' '" + escapeSingleQuoted(remoteCurrentLink) + "'";
            SshExecResult prepRes = SshRemoteClient.execCommand(session, prepScript, properties.getSshCommandTimeoutSeconds());
            if (prepRes.exitCode() != 0) {
                throw new BusinessException(500, String.format(
                        "Failed to prepare remote release directory on server [%s (%s)]: %s",
                        server.getServerId(), server.getHost(), prepRes.combinedOutput()));
            }

            // 3. 执行远程重启（支持自定义重启脚本或内置优雅停机 + nohup 启动）
            if (StringUtils.hasText(server.getCustomRestartCommand())) {
                log.info("Executing custom SSH restart command on [{}@{}]: {}",
                        server.getUsername(), server.getHost(), server.getCustomRestartCommand());
                String customCmd = String.format(
                        "source /etc/profile >/dev/null 2>&1 || true; " +
                        "source ~/.bash_profile >/dev/null 2>&1 || true; " +
                        "export DEPLOY_DIR='%s' BUILD_ID='%s' JAR_PATH='%s'; " +
                        "cd '%s' && %s",
                        escapeSingleQuoted(baseDir),
                        escapeSingleQuoted(buildId),
                        escapeSingleQuoted(remoteJarPath),
                        escapeSingleQuoted(baseDir),
                        server.getCustomRestartCommand());
                SshExecResult res = SshRemoteClient.execCommand(
                        session, wrapBashLogin(customCmd), properties.getSshCommandTimeoutSeconds());
                if (res.exitCode() != 0) {
                    throw new BusinessException(500, String.format(
                            "Custom restart command failed on server [%s] (exitCode=%d): %s",
                            server.getHost(), res.exitCode(), res.combinedOutput()));
                }
            } else {
                // 3.1 优雅停止远程旧进程（优先自定义停机命令，否则按 app.pid 与 releases 目录匹配停止所有旧版本实例）
                stopServerProcess(session, project, server, baseDir, remotePidFile);

                // 3.2 通过 SSH 后台启动新进程并记录真实 JVM PID，同时关闭继承 FD 确保 SSH 通道正常返回 EOF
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

                log.info("Starting remote Java process via SSH on [{}@{}], buildId=[{}]",
                        server.getUsername(), server.getHost(), buildId);
                SshExecResult startRes = SshRemoteClient.execCommand(
                        session, wrapBashLogin(startScript), properties.getSshCommandTimeoutSeconds());

                if (startRes.exitCode() != 0) {
                    throw new BusinessException(500, String.format(
                            "Remote application failed to start on server [%s (%s)]:\n%s",
                            server.getServerId(), server.getHost(), startRes.combinedOutput()));
                }
            }

            // 3.3 仅在进程确认启动成功后更新远程 current.build
            String markBuildScript = "echo '" + escapeSingleQuoted(buildId) + "' > '" + escapeSingleQuoted(remoteBuildFile) + "'";
            SshExecResult markRes = SshRemoteClient.execCommand(
                    session, markBuildScript, properties.getSshCommandTimeoutSeconds());
            if (markRes.exitCode() != 0) {
                throw new BusinessException(500, String.format(
                        "Failed to update remote current.build on server [%s (%s)]: %s",
                        server.getServerId(), server.getHost(), markRes.combinedOutput()));
            }

            // 4. 查询最新远程运行状态并返回
            return querySingleServerStatus(session, project, server);
        } finally {
            if (session != null && session.isConnected()) {
                session.disconnect();
            }
        }
    }

    /**
     * 远程停止项目进程（支持全部节点或指定 serverId）
     */
    public synchronized RuntimeStatusInfo stop(String projectId, String serverId) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        List<RemoteServerConfig> targetServers = selectTargetServers(project, serverId);
        List<NodeRuntimeStatus> nodeStatuses = new ArrayList<>();

        for (RemoteServerConfig server : targetServers) {
            String baseDir = SshRemoteClient.normalizeRemotePath(server.getRemoteDeployDir());
            String remotePidFile = baseDir + "/run/app.pid";
            Session session = null;
            try {
                session = SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs());
                stopServerProcess(session, project, server, baseDir, remotePidFile);
                nodeStatuses.add(querySingleServerStatus(session, project, server));
            } finally {
                if (session != null && session.isConnected()) {
                    session.disconnect();
                }
            }
        }
        return buildOverallStatus(projectId, project.getCurrentDeployedBuildId(), nodeStatuses);
    }

    /**
     * 远程重启项目进程（优先按目标节点当前已部署的 buildId 重启；若未记录或不可用则回退到 currentDeployedBuildId / latestBuildId）
     */
    public synchronized RuntimeStatusInfo restart(String projectId, String serverId) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        List<RemoteServerConfig> targetServers = selectTargetServers(project, serverId);
        String targetBuildId = resolveRestartBuildId(project, targetServers);

        DeployRequest req = new DeployRequest();
        req.setBuildId(targetBuildId);
        req.setServerId(serverId);
        return deploy(projectId, req);
    }

    /**
     * 通过 SSH 查询所有远程节点的实时进程状态
     */
    public RuntimeStatusInfo getStatus(String projectId) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        List<NodeRuntimeStatus> nodeStatuses = new ArrayList<>();

        for (RemoteServerConfig server : project.getRemoteServers()) {
            Session session = null;
            try {
                session = SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs());
                nodeStatuses.add(querySingleServerStatus(session, project, server));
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
                        "SSH check failed: " + e.getMessage(),
                        LocalDateTime.now()
                ));
            } finally {
                if (session != null && session.isConnected()) {
                    session.disconnect();
                }
            }
        }
        return buildOverallStatus(projectId, project.getCurrentDeployedBuildId(), nodeStatuses);
    }

    /**
     * 通过 SSH 实时读取远程服务器上的运行日志末尾 N 行
     */
    public List<String> tailRuntimeLogs(String projectId, String serverId, int lines) {
        ProjectConfig project = workspaceRepository.getProjectOrThrow(projectId);
        List<RemoteServerConfig> servers = selectTargetServers(project, serverId);
        RemoteServerConfig targetServer = servers.get(0);

        String baseDir = SshRemoteClient.normalizeRemotePath(targetServer.getRemoteDeployDir());
        String remoteLogFile = project.getBuildTool() == BuildTool.STATIC
                ? baseDir + "/.quickdeploy/deploy.log"
                : baseDir + "/logs/app.log";
        int safeLines = Math.max(1, Math.min(lines, 5000));

        Session session = null;
        try {
            session = SshRemoteClient.openSession(targetServer, properties.getSshConnectTimeoutMs());
            String cmd = String.format("if [ -f '%s' ]; then tail -n %d '%s'; else echo 'Log file not found: %s'; fi",
                    remoteLogFile, safeLines, remoteLogFile, remoteLogFile);
            SshExecResult result = SshRemoteClient.execCommand(session, cmd, properties.getSshCommandTimeoutSeconds());
            if (!StringUtils.hasText(result.stdout())) {
                return Collections.emptyList();
            }
            return Arrays.asList(result.stdout().split("\\r?\\n"));
        } finally {
            if (session != null && session.isConnected()) {
                session.disconnect();
            }
        }
    }

    private void stopRemoteProcessViaSsh(Session session,
                                         RemoteServerConfig server,
                                         String remotePidFile,
                                         String fallbackMatchPattern) {
        long stopTimeout = Math.max(1, properties.getStopTimeoutSeconds());
        String stopScript = buildStopScript(remotePidFile, fallbackMatchPattern, stopTimeout);
        log.info("Stopping existing remote process via SSH on [{}@{}]", server.getUsername(), server.getHost());
        SshExecResult stopRes = SshRemoteClient.execCommand(
                session, wrapBashLogin(stopScript), properties.getSshCommandTimeoutSeconds());
        if (stopRes.exitCode() != 0) {
            log.warn("Stop process script exited with code {} on [{}]: {}",
                    stopRes.exitCode(), server.getHost(), stopRes.combinedOutput());
        }
    }

    private NodeRuntimeStatus querySingleServerStatus(Session session,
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
            SshExecResult res = SshRemoteClient.execCommand(
                    session, wrapBashLogin(staticStatusScript), properties.getSshCommandTimeoutSeconds());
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

        String statusScript = buildStatusScript(remoteBuildFile, remotePidFile, baseDir);

        SshExecResult res = SshRemoteClient.execCommand(
                session, wrapBashLogin(statusScript), properties.getSshCommandTimeoutSeconds());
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
                    "Process is running on remote server",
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

    private void stopServerProcess(Session session,
                                   ProjectConfig project,
                                   RemoteServerConfig server,
                                   String baseDir,
                                   String remotePidFile) {
        if (StringUtils.hasText(server.getCustomStopCommand())) {
            log.info("Executing custom SSH stop command on [{}@{}]: {}",
                    server.getUsername(), server.getHost(), server.getCustomStopCommand());
            SshExecResult res = SshRemoteClient.execCommand(
                    session, wrapBashLogin(server.getCustomStopCommand()), properties.getSshCommandTimeoutSeconds());
            if (res.exitCode() != 0) {
                log.warn("Custom stop command returned non-zero exitCode={} on server [{}]: {}",
                        res.exitCode(), server.getHost(), res.combinedOutput());
            }
        } else if (project.getBuildTool() != BuildTool.STATIC) {
            stopRemoteProcessViaSsh(session, server, remotePidFile, baseDir + "/releases/");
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
            Session session = null;
            try {
                session = SshRemoteClient.openSession(server, properties.getSshConnectTimeoutMs());
                String cmd = "cat '" + escapeSingleQuoted(remoteBuildFile) + "' 2>/dev/null | tr -d '[:space:]'";
                SshExecResult res = SshRemoteClient.execCommand(session, cmd, properties.getSshCommandTimeoutSeconds());
                if (res.exitCode() == 0 && StringUtils.hasText(res.stdout())) {
                    foundIds.add(res.stdout().trim());
                }
            } catch (Exception e) {
                log.debug("Failed to probe remote current.build on [{}@{}]: {}",
                        server.getUsername(), server.getHost(), e.getMessage());
            } finally {
                if (session != null && session.isConnected()) {
                    session.disconnect();
                }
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
    static String buildStopScript(String remotePidFile, String fallbackMatchPattern, long stopTimeoutSeconds) {
        String pidFileEsc = escapeSingleQuoted(remotePidFile);
        long timeout = Math.max(1, stopTimeoutSeconds);
        String lookup = buildProcessLookupPipeline(fallbackMatchPattern);
        StringBuilder sb = new StringBuilder();
        sb.append("PIDS=''; ");
        sb.append("if [ -f '").append(pidFileEsc).append("' ]; then ");
        sb.append("PID_VAL=$(cat '").append(pidFileEsc).append("' 2>/dev/null | tr -d '[:space:]'); ");
        sb.append("if [ -n \"$PID_VAL\" ] && [ \"$PID_VAL\" != \"$$\" ] && [ \"$PID_VAL\" != \"$PPID\" ] && kill -0 \"$PID_VAL\" 2>/dev/null; then ");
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
     * 生成远程状态探测脚本：先校验 app.pid，失效时通过防自匹配进程扫描兜底查找
     */
    static String buildStatusScript(String remoteBuildFile, String remotePidFile, String baseDir) {
        String buildFileEsc = escapeSingleQuoted(remoteBuildFile);
        String pidFileEsc = escapeSingleQuoted(remotePidFile);
        String lookup = buildProcessLookupPipeline(baseDir + "/releases/");
        return "BUILD_ID=$(cat '" + buildFileEsc + "' 2>/dev/null | tr -d '[:space:]'); "
                + "PID=''; "
                + "if [ -f '" + pidFileEsc + "' ]; then PID=$(cat '" + pidFileEsc + "' 2>/dev/null | tr -d '[:space:]'); fi; "
                + "if [ -n \"$PID\" ] && { [ \"$PID\" = \"$$\" ] || [ \"$PID\" = \"$PPID\" ] || ! kill -0 \"$PID\" 2>/dev/null; }; then PID=''; fi; "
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
    static String buildProcessLookupPipeline(String matchPattern) {
        if (!StringUtils.hasText(matchPattern)) {
            return "";
        }
        String normalized = matchPattern.trim();
        int splitIndex = Math.max(1, normalized.length() / 2);
        String p1 = escapeSingleQuoted(normalized.substring(0, splitIndex).replace("\\", "\\\\"));
        String p2 = escapeSingleQuoted(normalized.substring(splitIndex).replace("\\", "\\\\"));
        return "ps -eo pid=,args= 2>/dev/null | awk -v p1='" + p1 + "' -v p2='" + p2 + "' "
                + "-v self=\"$$\" -v parent=\"$PPID\" "
                + "'BEGIN { pat = p1 p2 } "
                + "$1 != self && $1 != parent && index($0, pat) > 0 "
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
                    "Project [" + project.getProjectId() + "] has no remote SSH servers configured.");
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
                    "Remote server [" + serverId + "] not found in project [" + project.getProjectId() + "].");
        }
        return matched;
    }

    private RuntimeStatusInfo buildOverallStatus(String projectId,
                                                 String deployedBuildId,
                                                 List<NodeRuntimeStatus> nodes) {
        boolean anyRunning = nodes.stream().anyMatch(n -> n.status() == AppStatus.RUNNING);
        boolean anyFailed = nodes.stream().anyMatch(n -> n.status() == AppStatus.FAILED);
        AppStatus overall = anyRunning ? AppStatus.RUNNING : (anyFailed ? AppStatus.FAILED : AppStatus.STOPPED);
        return new RuntimeStatusInfo(projectId, overall, deployedBuildId, nodes, LocalDateTime.now());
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
