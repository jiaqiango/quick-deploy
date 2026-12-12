package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.ApiResponse;
import com.example.quickdeploy.model.FileDirectoryListing;
import com.example.quickdeploy.model.FileEntry;
import com.example.quickdeploy.service.FileTransferService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * REST endpoints for controlled-root file browsing, upload, download, and deletion.
 */
@RestController
@RequestMapping("/api/files")
public class FileTransferController {
    private final FileTransferService fileTransferService;

    public FileTransferController(FileTransferService fileTransferService) {
        this.fileTransferService = fileTransferService;
    }

    @GetMapping
    public ApiResponse<FileDirectoryListing> list(@RequestParam(value = "path", required = false) String path) {
        return ApiResponse.ok(fileTransferService.listDirectory(path));
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<FileEntry> upload(
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "path", required = false) String path,
            @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite) {
        FileEntry entry = fileTransferService.uploadFile(path, file, overwrite);
        return ApiResponse.ok("File uploaded", entry);
    }

    @GetMapping("/download")
    public void download(@RequestParam("path") String path, HttpServletResponse response) throws IOException {
        FileTransferService.DownloadTarget target = fileTransferService.prepareDownload(path);
        try {
            String safeName = target.name().replaceAll("\\p{Cntrl}", "_");
            response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment().filename(safeName, StandardCharsets.UTF_8).build().toString());
            fileTransferService.writeDownload(target, response.getOutputStream());
        } catch (IOException | RuntimeException e) {
            if (!response.isCommitted()) {
                response.reset();
            }
            throw e;
        }
    }

    @DeleteMapping
    public ApiResponse<Void> delete(@RequestParam("path") String path) {
        fileTransferService.deleteEntry(path);
        return ApiResponse.ok("Entry deleted", null);
    }
}
