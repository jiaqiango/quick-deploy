package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.ApiResponse;
import com.example.quickdeploy.model.BuildRecord;
import com.example.quickdeploy.model.PipelineResult;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RuntimeLogFile;
import com.example.quickdeploy.model.RuntimeStatusInfo;
import com.example.quickdeploy.model.ShellExecResult;
import com.example.quickdeploy.model.SourceUploadResult;
import com.example.quickdeploy.model.DeploymentRecord;
import com.example.quickdeploy.model.dto.BuildRequest;
import com.example.quickdeploy.model.dto.DeployRequest;
import com.example.quickdeploy.model.dto.ProjectRequest;
import com.example.quickdeploy.model.dto.ShellExecRequest;
import com.example.quickdeploy.service.BuildService;
import com.example.quickdeploy.service.DeployService;
import com.example.quickdeploy.service.ProjectService;
import com.example.quickdeploy.service.SourceUploadService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects")
public class DeployController {

    private final ProjectService projectService;
    private final SourceUploadService sourceUploadService;
    private final BuildService buildService;
    private final DeployService deployService;

    public DeployController(ProjectService projectService,
                            SourceUploadService sourceUploadService,
                            BuildService buildService,
                            DeployService deployService) {
        this.projectService = projectService;
        this.sourceUploadService = sourceUploadService;
        this.buildService = buildService;
        this.deployService = deployService;
    }

    // ==================== 1. 项目配置管理 ====================

    @PostMapping
    public ApiResponse<ProjectConfig> saveOrUpdateProject(@Valid @RequestBody ProjectRequest request) {
        return ApiResponse.ok("Project saved", projectService.saveOrUpdateProject(request));
    }

    @GetMapping
    public ApiResponse<List<ProjectConfig>> listProjects() {
        return ApiResponse.ok(projectService.listProjects());
    }

    @GetMapping("/{projectId}")
    public ApiResponse<ProjectConfig> getProject(@PathVariable String projectId) {
        return ApiResponse.ok(projectService.getProject(projectId));
    }

    // ==================== 2. 源码包上传 ====================

    @PostMapping(value = "/{projectId}/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<SourceUploadResult> uploadSource(
            @PathVariable String projectId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "version", required = false) String version) {
        SourceUploadResult result = sourceUploadService.uploadSource(projectId, file, version);
        return ApiResponse.ok("Source archive uploaded and extracted", result);
    }

    // ==================== 3. 编译打包与构建记录 ====================

    @PostMapping("/{projectId}/build")
    public ApiResponse<BuildRecord> triggerBuild(
            @PathVariable String projectId,
            @RequestBody(required = false) BuildRequest request) {
        BuildRecord record = buildService.triggerBuild(projectId, request);
        String msg = (request != null && request.isAsync())
                ? "Build task submitted asynchronously"
                : "Build completed successfully";
        return ApiResponse.ok(msg, record);
    }

    @GetMapping("/{projectId}/builds")
    public ApiResponse<List<BuildRecord>> listBuilds(@PathVariable String projectId) {
        return ApiResponse.ok(buildService.listBuildRecords(projectId));
    }

    @GetMapping("/{projectId}/builds/{buildId}")
    public ApiResponse<BuildRecord> getBuildDetail(
            @PathVariable String projectId,
            @PathVariable String buildId) {
        return ApiResponse.ok(buildService.getBuildRecord(projectId, buildId));
    }

    @GetMapping("/{projectId}/builds/{buildId}/log")
    public ApiResponse<List<String>> getBuildLog(
            @PathVariable String projectId,
            @PathVariable String buildId,
            @RequestParam(value = "lines", defaultValue = "200") int lines) {
        return ApiResponse.ok(buildService.tailBuildLogs(projectId, buildId, lines));
    }

    // ==================== 4. 产物投放与目标节点启停管控（SSH 远程 / 本机） ====================

    @PostMapping("/{projectId}/deploy")
    public ApiResponse<RuntimeStatusInfo> deploy(
            @PathVariable String projectId,
            @RequestBody(required = false) DeployRequest request) {
        RuntimeStatusInfo status = deployService.deploy(projectId, request);
        return ApiResponse.ok("Artifact delivered to target node and application started", status);
    }

    @PostMapping("/{projectId}/stop")
    public ApiResponse<RuntimeStatusInfo> stop(
            @PathVariable String projectId,
            @RequestParam(value = "serverId", required = false) String serverId) {
        RuntimeStatusInfo status = deployService.stop(projectId, serverId);
        return ApiResponse.ok("Application stopped on target node", status);
    }

    @PostMapping("/{projectId}/restart")
    public ApiResponse<RuntimeStatusInfo> restart(
            @PathVariable String projectId,
            @RequestParam(value = "serverId", required = false) String serverId) {
        RuntimeStatusInfo status = deployService.restart(projectId, serverId);
        return ApiResponse.ok("Application restarted on target node", status);
    }

    @GetMapping("/{projectId}/status")
    public ApiResponse<RuntimeStatusInfo> getStatus(@PathVariable String projectId) {
        return ApiResponse.ok(deployService.getStatus(projectId));
    }

    @GetMapping("/{projectId}/logs")
    public ApiResponse<List<String>> getRuntimeLogs(
            @PathVariable String projectId,
            @RequestParam(value = "serverId", required = false) String serverId,
            @RequestParam(value = "lines", defaultValue = "200") int lines) {
        return ApiResponse.ok(deployService.tailRuntimeLogs(projectId, serverId, lines));
    }

    @GetMapping("/{projectId}/logs/files")
    public ApiResponse<List<RuntimeLogFile>> listRuntimeLogFiles(@PathVariable String projectId,
                                                               @RequestParam String serverId) throws IOException {
        return ApiResponse.ok(deployService.listRuntimeLogFiles(projectId, serverId));
    }

    @GetMapping("/{projectId}/logs/download")
    public void downloadRuntimeLogFile(@PathVariable String projectId,
                                       @RequestParam String serverId,
                                       @RequestParam String path,
                                       HttpServletResponse response) throws IOException {
        try {
            String filename = path.substring(path.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "_");
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString());
            deployService.downloadRuntimeLogFile(projectId, serverId, path, response.getOutputStream());
        } catch (IOException | RuntimeException e) {
            // The encrypted API captures the response before sending it, so failures can still return JSON.
            if (!response.isCommitted()) {
                response.reset();
            }
            throw e;
        }
    }

    @PostMapping("/{projectId}/shell")
    public ApiResponse<ShellExecResult> executeShell(
            @PathVariable String projectId,
            @Valid @RequestBody ShellExecRequest request) {
        return ApiResponse.ok(deployService.executeShell(projectId, request));
    }

    // ==================== 5. 一键上传+编译+部署流水线 ====================

    @PostMapping("/{projectId}/plugin/install")
    public ApiResponse<List<Map<String, Object>>> installPlugin(@PathVariable String projectId,
            @RequestParam(value = "serverId", required = false) String serverId) {
        return ApiResponse.ok(deployService.installPlugin(projectId, serverId));
    }

    @GetMapping("/{projectId}/plugin/status")
    public ApiResponse<List<Map<String, Object>>> pluginStatus(@PathVariable String projectId,
            @RequestParam(value = "serverId", required = false) String serverId) {
        return ApiResponse.ok(deployService.pluginStatus(projectId, serverId));
    }

    @GetMapping("/{projectId}/deployments")
    public ApiResponse<List<DeploymentRecord>> deployments(@PathVariable String projectId) {
        return ApiResponse.ok(deployService.listDeployments(projectId));
    }

    @GetMapping("/{projectId}/deployments/{deploymentId}")
    public ApiResponse<DeploymentRecord> deployment(@PathVariable String projectId, @PathVariable String deploymentId) {
        return ApiResponse.ok(deployService.getDeployment(projectId, deploymentId));
    }

    @PostMapping(value = "/{projectId}/pipeline", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<PipelineResult> uploadBuildAndDeploy(
            @PathVariable String projectId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "version", required = false) String version) {
        // 1. 上传并解压源码
        SourceUploadResult uploadResult = sourceUploadService.uploadSource(projectId, file, version);

        // 2. 同步执行编译打包
        BuildRequest buildReq = new BuildRequest();
        buildReq.setAsync(false);
        buildReq.setAutoDeploy(false);
        BuildRecord buildRecord = buildService.triggerBuild(projectId, buildReq);

        // 3. 部署最新构建产物
        DeployRequest deployReq = new DeployRequest();
        deployReq.setBuildId(buildRecord.getBuildId());
        RuntimeStatusInfo runtimeStatus = deployService.deploy(projectId, deployReq);

        return ApiResponse.ok("Pipeline (upload -> build -> deploy) succeeded",
                new PipelineResult(uploadResult, buildRecord, runtimeStatus));
    }
}
