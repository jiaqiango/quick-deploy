package com.example.quickdeploy.console;

import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

@Controller
class PluginPagesController {
    private static final MediaType HTML = MediaType.parseMediaType("text/html;charset=UTF-8");
    private final PluginManager plugins;
    private final PluginStore store;
    private final ServletContext servletContext;

    PluginPagesController(PluginManager plugins, PluginStore store, ServletContext servletContext) {
        this.plugins = plugins;
        this.store = store;
        this.servletContext = servletContext;
    }

    @GetMapping({"/projects.html", "/project.html", "/project-edit.html", "/databases.html", "/git-mirrors.html", "/files.html"})
    ResponseEntity<String> page(HttpServletRequest request) throws IOException {
        String name = UrlPathHelper.defaultInstance.getPathWithinApplication(request).substring(1);
        for (PluginDefinition definition : PluginDefinition.values()) {
            if (definition.pages.contains(name)) {
                var installed = plugins.active(definition);
                if (installed == null) {
                    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(HTML)
                            .cacheControl(CacheControl.noStore())
                            .body("<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><title>"
                                    + definition.label + "</title><p>" + definition.label
                                    + "插件尚未启用。</p><p><a href=\"plugins.html\">打开插件管理</a></p></html>");
                }
                String assets = "plugin-assets/" + definition.id + "/" + installed.version();
                String html = Files.readString(installed.web().resolve(name)).replace("{{PLUGIN_ASSETS}}", assets);
                return ResponseEntity.ok().contentType(HTML).cacheControl(CacheControl.noStore()).body(html);
            }
        }
        return ResponseEntity.notFound().build();
    }

    @GetMapping("/plugin-assets/{id}/{version}/assets/{*asset}")
    ResponseEntity<Resource> asset(@PathVariable String id, @PathVariable String version,
                                   @PathVariable String asset) throws IOException {
        PluginDefinition definition = PluginDefinition.byId(id);
        if (definition == null || asset.length() < 2 || asset.charAt(0) != '/') {
            return ResponseEntity.notFound().build();
        }
        Path directory = store.web(definition, version).resolve("assets");
        Path file = directory.resolve(asset.substring(1)).normalize();
        if (!file.startsWith(directory) || !Files.isRegularFile(file)
                || !file.toRealPath().startsWith(directory.toRealPath())) {
            return ResponseEntity.notFound().build();
        }
        String contentType = servletContext.getMimeType(file.getFileName().toString());
        MediaType type = contentType == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(contentType);
        return ResponseEntity.ok().contentType(type).header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
                .body(new FileSystemResource(file));
    }
}
