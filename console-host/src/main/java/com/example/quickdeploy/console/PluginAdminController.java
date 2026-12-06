package com.example.quickdeploy.console;

import com.example.quickdeploy.common.ApiResponse;
import com.example.quickdeploy.common.BusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

@RestController
@RequestMapping("/api/console/plugins")
class PluginAdminController {
    private final PluginManager plugins;

    PluginAdminController(PluginManager plugins) {
        this.plugins = plugins;
    }

    @GetMapping
    ApiResponse<List<PluginManager.Status>> list() {
        return ApiResponse.ok(plugins.list());
    }

    @PostMapping(value = "/{id}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<VersionRequest> upload(@PathVariable String id, @RequestPart("file") MultipartFile file) throws IOException {
        try (InputStream bundle = file.getInputStream()) {
            return ApiResponse.ok(new VersionRequest(plugins.upload(requirePlugin(id), bundle).version()));
        }
    }

    @PostMapping("/{id}/activate")
    @ResponseStatus(HttpStatus.ACCEPTED)
    ApiResponse<PluginManager.Status> activate(@PathVariable String id, @RequestBody VersionRequest request) throws IOException {
        return ApiResponse.ok(plugins.activate(requirePlugin(id), request.version()));
    }

    private static PluginDefinition requirePlugin(String id) {
        PluginDefinition definition = PluginDefinition.byId(id);
        if (definition == null) {
            throw new BusinessException(404, "Unknown console plugin");
        }
        return definition;
    }

    record VersionRequest(String version) {
    }
}
