package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.FileTransferProperties;
import com.example.quickdeploy.model.FileDirectoryListing;
import com.example.quickdeploy.model.FileEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FileTransferServiceTest {
    @TempDir
    Path tempDir;

    private FileTransferService newService(Path workspace, String customRoot, long maxBytes, int maxEntries) {
        FileTransferProperties props = new FileTransferProperties();
        props.setWorkspaceRoot(workspace.toString());
        props.setFileTransferRoot(customRoot);
        props.setFileTransferMaxBytes(maxBytes);
        props.setFileTransferMaxEntries(maxEntries);
        return new FileTransferService(props);
    }

    private FileTransferService defaultService() {
        return newService(tempDir.resolve("workspace"), "", FileTransferProperties.HARD_MAX_BYTES, 5000);
    }

    @Test
    void initializesDefaultAndCustomRootsAndRejectsInvalidRoots() throws Exception {
        Path workspace = tempDir.resolve("ws");
        FileTransferService def = newService(workspace, "", 1024, 100);
        Path expectedDefault = workspace.resolve(".file-transfer").resolve("files").toRealPath();
        assertTrue(Files.isDirectory(expectedDefault));
        assertEquals(expectedDefault.toString(), def.listDirectory("").rootPath());

        Path custom = tempDir.resolve("custom-share");
        FileTransferService customSvc = newService(workspace, custom.toString(), 1024, 100);
        assertEquals(custom.toRealPath().toString(), customSvc.listDirectory(null).rootPath());

        FileTransferProperties fsRootProps = new FileTransferProperties();
        fsRootProps.setFileTransferRoot("/");
        assertThrows(IllegalArgumentException.class, () -> new FileTransferService(fsRootProps));

        Path regularFile = tempDir.resolve("not-a-dir.txt");
        Files.writeString(regularFile, "x");
        assertThrows(IllegalStateException.class, () -> newService(workspace, regularFile.toString(), 1024, 100));

        Path linkRoot = tempDir.resolve("link-root");
        Files.createSymbolicLink(linkRoot, custom);
        assertThrows(IllegalStateException.class, () -> newService(workspace, linkRoot.toString(), 1024, 100));
    }

    @Test
    void listsDirectoriesFirstSortsCaseInsensitivelyAndTruncates() throws Exception {
        Path root = tempDir.resolve("root");
        Files.createDirectories(root.resolve("beta"));
        Files.createDirectories(root.resolve("Alpha/sub"));
        Files.writeString(root.resolve("zeta.txt"), "z");
        Files.writeString(root.resolve("a.txt"), "a");
        Files.writeString(root.resolve(".qd-upload-hidden.tmp"), "tmp");
        Files.createSymbolicLink(root.resolve("sym.txt"), root.resolve("a.txt"));

        FileTransferService service = newService(tempDir, root.toString(), 1024 * 1024, 4);
        FileDirectoryListing top = service.listDirectory("");
        assertFalse(top.truncated());
        assertNull(top.parentPath());
        assertEquals(List.of("Alpha", "beta", "a.txt", "zeta.txt"),
                top.entries().stream().map(FileEntry::name).toList());

        FileDirectoryListing sub = service.listDirectory("Alpha/sub");
        assertEquals("Alpha/sub", sub.currentPath());
        assertEquals("Alpha", sub.parentPath());

        FileDirectoryListing alpha = service.listDirectory("Alpha");
        assertEquals("", alpha.parentPath());

        // Add more files to trigger truncation
        Files.writeString(root.resolve("b.txt"), "b");
        FileDirectoryListing truncated = service.listDirectory("");
        assertTrue(truncated.truncated());
        assertEquals(4, truncated.entries().size());
    }

    @Test
    void uploadsRegularChineseAndZeroByteFilesWithOverwriteAndSizeChecks() throws Exception {
        FileTransferService service = newService(tempDir.resolve("ws"), "", 16, 100);
        Path root = Path.of(service.listDirectory("").rootPath());
        Files.createDirectories(root.resolve("sub"));
        Files.createDirectories(root.resolve("existing-dir"));

        MockMultipartFile chinese = new MockMultipartFile("file", "测试报告.txt",
                "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
        FileEntry uploaded = service.uploadFile("sub", chinese, false);
        assertEquals("测试报告.txt", uploaded.name());
        assertEquals("sub/测试报告.txt", uploaded.path());
        assertEquals(5, uploaded.sizeBytes());

        // Zero-byte upload is allowed
        MockMultipartFile empty = new MockMultipartFile("file", "empty.bin", "application/octet-stream", new byte[0]);
        FileEntry emptyEntry = service.uploadFile("", empty, false);
        assertEquals(0, emptyEntry.sizeBytes());

        // Overwrite=false conflicts
        MockMultipartFile duplicate = new MockMultipartFile("file", "测试报告.txt",
                "text/plain", "world!".getBytes(StandardCharsets.UTF_8));
        BusinessException conflict = assertThrows(BusinessException.class,
                () -> service.uploadFile("sub", duplicate, false));
        assertEquals(409, conflict.getCode());

        // Overwrite=true replaces atomically
        FileEntry replaced = service.uploadFile("sub", duplicate, true);
        assertEquals(6, replaced.sizeBytes());
        assertEquals("world!", Files.readString(root.resolve("sub/测试报告.txt")));

        // Directory name collision
        MockMultipartFile dirCollision = new MockMultipartFile("file", "existing-dir",
                "application/octet-stream", new byte[]{1});
        BusinessException dirEx = assertThrows(BusinessException.class,
                () -> service.uploadFile("", dirCollision, true));
        assertEquals(409, dirEx.getCode());

        // Exceeds maxBytes (16)
        MockMultipartFile oversized = new MockMultipartFile("file", "big.bin",
                "application/octet-stream", new byte[17]);
        BusinessException sizeEx = assertThrows(BusinessException.class,
                () -> service.uploadFile("", oversized, false));
        assertEquals(413, sizeEx.getCode());
    }

    @Test
    void downloadsBinaryAndZeroByteFilesAndRejectsInvalidTargets() throws Exception {
        FileTransferService service = newService(tempDir.resolve("ws"), "", 32, 100);
        Path root = Path.of(service.listDirectory("").rootPath());
        Files.createDirectories(root.resolve("dir"));
        byte[] binary = new byte[]{0, 1, 2, (byte) 0xFF, 42};
        Files.write(root.resolve("data.bin"), binary);
        Files.write(root.resolve("empty.bin"), new byte[0]);
        Files.write(root.resolve("too-big.bin"), new byte[33]);

        FileTransferService.DownloadTarget target = service.prepareDownload("data.bin");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.writeDownload(target, out);
        assertArrayEquals(binary, out.toByteArray());

        FileTransferService.DownloadTarget emptyTarget = service.prepareDownload("empty.bin");
        ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
        service.writeDownload(emptyTarget, emptyOut);
        assertEquals(0, emptyOut.size());

        assertEquals(404, assertThrows(BusinessException.class, () -> service.prepareDownload("missing.bin")).getCode());
        assertEquals(400, assertThrows(BusinessException.class, () -> service.prepareDownload("dir")).getCode());
        assertEquals(413, assertThrows(BusinessException.class, () -> service.prepareDownload("too-big.bin")).getCode());
    }

    @Test
    void deletesFilesAndEmptyDirectoriesOnly() throws Exception {
        FileTransferService service = defaultService();
        Path root = Path.of(service.listDirectory("").rootPath());
        Files.createDirectories(root.resolve("empty-dir"));
        Files.createDirectories(root.resolve("non-empty"));
        Files.writeString(root.resolve("non-empty/item.txt"), "keep");
        Files.writeString(root.resolve("del.txt"), "bye");

        service.deleteEntry("del.txt");
        assertFalse(Files.exists(root.resolve("del.txt")));

        service.deleteEntry("empty-dir");
        assertFalse(Files.exists(root.resolve("empty-dir")));

        BusinessException nonEmpty = assertThrows(BusinessException.class, () -> service.deleteEntry("non-empty"));
        assertEquals(409, nonEmpty.getCode());
        assertTrue(Files.exists(root.resolve("non-empty/item.txt")));

        BusinessException rootDelete = assertThrows(BusinessException.class, () -> service.deleteEntry(""));
        assertEquals(400, rootDelete.getCode());
        assertEquals(404, assertThrows(BusinessException.class, () -> service.deleteEntry("nope.txt")).getCode());
    }

    @Test
    void blocksPathTraversalAndSymlinkEscapes() throws Exception {
        FileTransferService service = defaultService();
        Path root = Path.of(service.listDirectory("").rootPath());
        Path outsideDir = tempDir.resolve("outside");
        Files.createDirectories(outsideDir);
        Path outsideFile = outsideDir.resolve("secret.txt");
        Files.writeString(outsideFile, "top-secret");

        Files.createSymbolicLink(root.resolve("link-file.txt"), outsideFile);
        Files.createSymbolicLink(root.resolve("link-dir"), outsideDir);

        for (String badPath : List.of("../outside/secret.txt", "/etc/passwd", "a\\b", "a//b", "a/./b", ".qd-upload-1", "a\0b")) {
            assertEquals(400, assertThrows(BusinessException.class, () -> service.listDirectory(badPath)).getCode(), badPath);
            assertEquals(400, assertThrows(BusinessException.class, () -> service.prepareDownload(badPath)).getCode(), badPath);
            assertEquals(400, assertThrows(BusinessException.class, () -> service.deleteEntry(badPath)).getCode(), badPath);
        }

        assertEquals(403, assertThrows(BusinessException.class, () -> service.prepareDownload("link-file.txt")).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> service.deleteEntry("link-file.txt")).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> service.listDirectory("link-dir")).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> service.prepareDownload("link-dir/secret.txt")).getCode());

        MockMultipartFile badUpload = new MockMultipartFile("file", "../evil.txt", "text/plain", new byte[]{1});
        assertEquals(400, assertThrows(BusinessException.class, () -> service.uploadFile("", badUpload, false)).getCode());
        assertEquals("top-secret", Files.readString(outsideFile));
    }
}
