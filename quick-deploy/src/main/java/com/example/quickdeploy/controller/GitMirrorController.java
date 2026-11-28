package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.ApiResponse;
import com.example.quickdeploy.model.GitMirrorConfig;
import com.example.quickdeploy.model.GitSyncRecord;
import com.example.quickdeploy.model.dto.GitMirrorRequest;
import com.example.quickdeploy.service.GitMirrorService;
import jakarta.validation.Valid;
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

import java.util.List;

@RestController
@RequestMapping("/api/git-mirrors")
public class GitMirrorController {

    private final GitMirrorService gitMirrorService;

    public GitMirrorController(GitMirrorService gitMirrorService) {
        this.gitMirrorService = gitMirrorService;
    }

    @PostMapping
    public ApiResponse<GitMirrorConfig> saveOrUpdateMirror(@Valid @RequestBody GitMirrorRequest request) {
        return ApiResponse.ok("Git mirror saved", gitMirrorService.saveOrUpdateMirror(request));
    }

    @GetMapping
    public ApiResponse<List<GitMirrorConfig>> listMirrors() {
        return ApiResponse.ok(gitMirrorService.listMirrors());
    }

    @GetMapping("/{mirrorId}")
    public ApiResponse<GitMirrorConfig> getMirror(@PathVariable String mirrorId) {
        return ApiResponse.ok(gitMirrorService.getMirror(mirrorId));
    }

    @PostMapping(value = "/{mirrorId}/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<GitSyncRecord> importPacket(
            @PathVariable String mirrorId,
            @RequestPart("file") MultipartFile file) {
        return ApiResponse.ok("Git sync packet imported, email rewritten, and pushed",
                gitMirrorService.importUploadedPacket(mirrorId, file));
    }

    @PostMapping("/{mirrorId}/scan-inbox")
    public ApiResponse<List<GitSyncRecord>> scanInbox(@PathVariable String mirrorId) {
        return ApiResponse.ok("Inbox scan completed", gitMirrorService.scanInbox(mirrorId));
    }

    @PostMapping("/{mirrorId}/rebuild")
    public ApiResponse<GitSyncRecord> rebuildMirror(@PathVariable String mirrorId) {
        return ApiResponse.ok("Git mirror email rules rebuilt and pushed", gitMirrorService.rebuildMirror(mirrorId));
    }

    @GetMapping("/{mirrorId}/records")
    public ApiResponse<List<GitSyncRecord>> listRecords(@PathVariable String mirrorId) {
        return ApiResponse.ok(gitMirrorService.listRecords(mirrorId));
    }

    @GetMapping("/{mirrorId}/logs")
    public ApiResponse<List<String>> tailLogs(
            @PathVariable String mirrorId,
            @RequestParam(value = "lines", defaultValue = "200") int lines) {
        return ApiResponse.ok(gitMirrorService.tailLogs(mirrorId, lines));
    }
}
