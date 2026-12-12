package com.example.quickdeploy.controller;

import com.example.quickdeploy.common.GlobalExceptionHandler;
import com.example.quickdeploy.config.FileTransferProperties;
import com.example.quickdeploy.service.FileTransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FileTransferControllerTest {
    @TempDir
    Path tempDir;

    private MockMvc mvc;
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        FileTransferProperties properties = new FileTransferProperties();
        properties.setWorkspaceRoot(tempDir.resolve("ws").toString());
        FileTransferService service = new FileTransferService(properties);
        root = Path.of(service.listDirectory("").rootPath());
        Files.createDirectories(root.resolve("docs"));
        mvc = MockMvcBuilders.standaloneSetup(new FileTransferController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void listsUploadsDownloadsAndDeletesFiles() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "说明.txt", MediaType.TEXT_PLAIN_VALUE, "hello-files".getBytes(StandardCharsets.UTF_8));

        mvc.perform(multipart("/api/files/upload").file(file).param("path", "docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.name").value("说明.txt"))
                .andExpect(jsonPath("$.data.path").value("docs/说明.txt"));

        mvc.perform(multipart("/api/files/upload").file(file).param("path", "docs"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));

        MockMultipartFile updated = new MockMultipartFile(
                "file", "说明.txt", MediaType.TEXT_PLAIN_VALUE, "updated".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/files/upload").file(updated).param("path", "docs").param("overwrite", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sizeBytes").value(7));

        mvc.perform(get("/api/files").param("path", "docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentPath").value("docs"))
                .andExpect(jsonPath("$.data.parentPath").value(""))
                .andExpect(jsonPath("$.data.entries[0].name").value("说明.txt"));

        mvc.perform(get("/api/files/download").param("path", "docs/说明.txt"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", MediaType.APPLICATION_OCTET_STREAM_VALUE))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(content().bytes("updated".getBytes(StandardCharsets.UTF_8)));

        mvc.perform(delete("/api/files").param("path", "docs/说明.txt"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        mvc.perform(get("/api/files/download").param("path", "docs/说明.txt"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(404));
    }
}
