package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.FileTransferProperties;
import com.example.quickdeploy.model.FileDirectoryListing;
import com.example.quickdeploy.model.FileEntry;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Controlled-root file browsing, upload, download, and deletion service.
 */
@Service
public class FileTransferService {
    private static final String TEMP_PREFIX = ".qd-upload-";
    private static final int MAX_SEGMENT_LENGTH = 255;
    private static final int COPY_BUFFER_SIZE = 32 * 1024;

    private final Path configuredRoot;
    private final long maxBytes;
    private final int maxEntries;

    public FileTransferService(FileTransferProperties properties) {
        long configuredMax = properties.getFileTransferMaxBytes();
        if (configuredMax < 1 || configuredMax > FileTransferProperties.HARD_MAX_BYTES) {
            throw new IllegalArgumentException("fileTransferMaxBytes must be between 1 and "
                    + FileTransferProperties.HARD_MAX_BYTES);
        }
        int configuredEntries = properties.getFileTransferMaxEntries();
        if (configuredEntries < 1) {
            throw new IllegalArgumentException("fileTransferMaxEntries must be at least 1");
        }
        this.maxBytes = configuredMax;
        this.maxEntries = configuredEntries;

        String rawRoot = properties.getFileTransferRoot();
        if (rawRoot == null || rawRoot.isBlank()) {
            this.configuredRoot = Path.of(properties.getWorkspaceRoot())
                    .toAbsolutePath().normalize()
                    .resolve(".file-transfer").resolve("files");
        } else {
            this.configuredRoot = Path.of(rawRoot.trim()).toAbsolutePath().normalize();
        }
        if (this.configuredRoot.getParent() == null) {
            throw new IllegalArgumentException("fileTransferRoot cannot be the filesystem root");
        }
        initializeRoot(this.configuredRoot);
    }

    /**
     * Descriptor of a validated file ready for streaming download.
     */
    public record DownloadTarget(Path file, String name, long sizeBytes) {
    }

    private record ResolvedPath(Path path, BasicFileAttributes attrs, String relativePath) {
    }

    private static void initializeRoot(Path root) {
        try {
            if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    throw new IllegalStateException("Controlled file root is invalid or a symbolic link: " + root);
                }
                return;
            }
            Files.createDirectories(root);
            BasicFileAttributes attrs = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                throw new IllegalStateException("Controlled file root is invalid or a symbolic link: " + root);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize controlled file root: " + root, e);
        }
    }

    private Path resolveRoot() {
        try {
            if (Files.notExists(configuredRoot, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(configuredRoot);
            }
            BasicFileAttributes attrs = Files.readAttributes(configuredRoot, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                throw new BusinessException(500, "受控文件根目录无效或为符号链接");
            }
            return configuredRoot.toRealPath();
        } catch (IOException e) {
            throw new BusinessException(500, "无法访问受控文件根目录", e);
        }
    }

    /**
     * Lists entries in the specified relative directory.
     */
    public FileDirectoryListing listDirectory(String path) {
        Path rootReal = resolveRoot();
        ResolvedPath dir = resolveExisting(rootReal, parseSegments(path, true));
        if (!dir.attrs().isDirectory()) {
            throw new BusinessException(400, "指定路径不是目录");
        }

        List<FileEntry> allEntries = new ArrayList<>();
        try (Stream<Path> children = Files.list(dir.path())) {
            for (Path child : (Iterable<Path>) children::iterator) {
                String name = child.getFileName().toString();
                if (name.startsWith(TEMP_PREFIX)) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException e) {
                    continue;
                }
                if (attrs.isSymbolicLink() || (!attrs.isDirectory() && !attrs.isRegularFile())) {
                    continue;
                }
                String childRelative = dir.relativePath().isEmpty() ? name : dir.relativePath() + "/" + name;
                long size = attrs.isDirectory() ? 0L : attrs.size();
                allEntries.add(new FileEntry(name, childRelative, attrs.isDirectory(), size,
                        attrs.lastModifiedTime().toInstant()));
            }
        } catch (IOException e) {
            throw new BusinessException(500, "读取目录内容失败", e);
        }

        allEntries.sort(Comparator.comparing(FileEntry::directory).reversed()
                .thenComparing(FileEntry::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(FileEntry::name));

        boolean truncated = allEntries.size() > maxEntries;
        List<FileEntry> visible = truncated ? List.copyOf(allEntries.subList(0, maxEntries)) : List.copyOf(allEntries);
        String parentPath = computeParentPath(dir.relativePath());
        return new FileDirectoryListing(dir.relativePath(), parentPath, rootReal.toString(), maxBytes, truncated, visible);
    }

    /**
     * Uploads a file into the target directory using atomic staging.
     */
    public FileEntry uploadFile(String dirPath, MultipartFile file, boolean overwrite) {
        if (file == null) {
            throw new BusinessException(400, "请选择要上传的文件");
        }
        String filename = validateFileName(file.getOriginalFilename());
        if (file.getSize() > maxBytes) {
            throw new BusinessException(413, "文件大小超过上限");
        }

        Path rootReal = resolveRoot();
        ResolvedPath dir = resolveExisting(rootReal, parseSegments(dirPath, true));
        if (!dir.attrs().isDirectory()) {
            throw new BusinessException(400, "目标路径不是目录");
        }

        Path target = dir.path().resolve(filename);
        checkTargetBeforeStaging(target, filename, overwrite);

        Path staged;
        try {
            staged = Files.createTempFile(dir.path(), TEMP_PREFIX, ".tmp");
        } catch (IOException e) {
            throw new BusinessException(500, "无法创建临时上传文件", e);
        }

        try {
            stageUploadContent(file, staged);
            placeStagedFile(staged, target, filename, overwrite);

            BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new BusinessException(500, "上传后的目标文件状态异常");
            }
            String relative = dir.relativePath().isEmpty() ? filename : dir.relativePath() + "/" + filename;
            return new FileEntry(filename, relative, false, attrs.size(), attrs.lastModifiedTime().toInstant());
        } catch (IOException e) {
            throw new BusinessException(500, "保存上传文件失败", e);
        } finally {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException ignored) {
                // Best-effort cleanup of staging file.
            }
        }
    }

    /**
     * Validates a file before streaming it for download.
     */
    public DownloadTarget prepareDownload(String filePath) {
        Path rootReal = resolveRoot();
        ResolvedPath resolved = resolveExisting(rootReal, parseSegments(filePath, false));
        if (resolved.attrs().isDirectory()) {
            throw new BusinessException(400, "不支持直接下载目录");
        }
        if (!resolved.attrs().isRegularFile()) {
            throw new BusinessException(400, "仅支持下载普通文件");
        }
        if (resolved.attrs().size() > maxBytes) {
            throw new BusinessException(413, "文件大小超过单次传输上限");
        }
        return new DownloadTarget(resolved.path(), resolved.path().getFileName().toString(), resolved.attrs().size());
    }

    /**
     * Streams a previously prepared download target to the output stream.
     */
    public void writeDownload(DownloadTarget target, OutputStream output) throws IOException {
        try (InputStream input = Files.newInputStream(target.file(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[COPY_BUFFER_SIZE];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new BusinessException(413, "文件大小超过单次传输上限");
                }
                output.write(buffer, 0, read);
            }
            output.flush();
        } catch (NoSuchFileException e) {
            throw new BusinessException(404, "目标文件或目录不存在", e);
        }
    }

    /**
     * Deletes a regular file or an empty directory.
     */
    public void deleteEntry(String path) {
        Path rootReal = resolveRoot();
        ResolvedPath resolved = resolveExisting(rootReal, parseSegments(path, false));
        try {
            if (resolved.attrs().isRegularFile()) {
                Files.delete(resolved.path());
            } else if (resolved.attrs().isDirectory()) {
                Files.delete(resolved.path());
            } else {
                throw new BusinessException(400, "不支持删除该类型条目");
            }
        } catch (DirectoryNotEmptyException e) {
            throw new BusinessException(409, "目录非空，请先删除目录内的文件后再删除该目录", e);
        } catch (NoSuchFileException e) {
            throw new BusinessException(404, "目标文件或目录不存在", e);
        } catch (IOException e) {
            throw new BusinessException(500, "删除失败", e);
        }
    }

    private void checkTargetBeforeStaging(Path target, String filename, boolean overwrite) {
        try {
            BasicFileAttributes existing = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (existing.isSymbolicLink()) {
                throw new BusinessException(403, "不允许访问符号链接");
            }
            if (existing.isDirectory()) {
                throw new BusinessException(409, "目标位置存在同名目录");
            }
            if (!overwrite) {
                throw new BusinessException(409, "目标文件已存在：" + filename);
            }
        } catch (NoSuchFileException ignored) {
            // Target does not exist yet.
        } catch (IOException e) {
            throw new BusinessException(500, "检查目标文件状态失败", e);
        }
    }

    private void stageUploadContent(MultipartFile file, Path staged) throws IOException {
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        long written = 0;
        try (InputStream input = file.getInputStream();
             OutputStream output = Files.newOutputStream(staged)) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                written += read;
                if (written > maxBytes) {
                    throw new BusinessException(413, "文件大小超过上限");
                }
                output.write(buffer, 0, read);
            }
        }
    }

    private void placeStagedFile(Path staged, Path target, String filename, boolean overwrite) throws IOException {
        if (!overwrite) {
            // Re-check before non-overwriting placement; avoid ATOMIC_MOVE alone because POSIX overwrites silently.
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new BusinessException(409, "目标文件已存在：" + filename);
            }
            try {
                Files.createLink(target, staged);
                return;
            } catch (FileAlreadyExistsException e) {
                throw new BusinessException(409, "目标文件已存在：" + filename, e);
            } catch (UnsupportedOperationException e) {
                try {
                    Files.move(staged, target);
                    return;
                } catch (FileAlreadyExistsException ex) {
                    throw new BusinessException(409, "目标文件已存在：" + filename, ex);
                }
            }
        }

        try {
            BasicFileAttributes existing = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (existing.isSymbolicLink()) {
                throw new BusinessException(403, "不允许覆盖符号链接");
            }
            if (existing.isDirectory()) {
                throw new BusinessException(409, "目标位置存在同名目录");
            }
        } catch (NoSuchFileException ignored) {
            // Target removed concurrently; proceed with overwrite move.
        }

        try {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static List<String> parseSegments(String rawPath, boolean allowRoot) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            if (allowRoot) {
                return List.of();
            }
            throw new BusinessException(400, "文件路径不能为空");
        }
        if (rawPath.startsWith("/") || rawPath.endsWith("/")
                || rawPath.indexOf('\\') >= 0 || rawPath.indexOf('\0') >= 0
                || hasIsoControl(rawPath)) {
            throw new BusinessException(400, "无效的文件路径");
        }
        String[] parts = rawPath.split("/", -1);
        List<String> segments = new ArrayList<>(parts.length);
        for (String segment : parts) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)
                    || segment.length() > MAX_SEGMENT_LENGTH || segment.startsWith(TEMP_PREFIX)) {
                throw new BusinessException(400, "无效的文件路径");
            }
            segments.add(segment);
        }
        return List.copyOf(segments);
    }

    private static String validateFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new BusinessException(400, "无效的文件名");
        }
        if (rawName.length() > MAX_SEGMENT_LENGTH
                || ".".equals(rawName) || "..".equals(rawName)
                || rawName.indexOf('/') >= 0 || rawName.indexOf('\\') >= 0
                || rawName.indexOf('\0') >= 0 || hasIsoControl(rawName)
                || rawName.startsWith(TEMP_PREFIX)) {
            throw new BusinessException(400, "无效的文件名");
        }
        return rawName;
    }

    private static boolean hasIsoControl(String value) {
        return value.chars().anyMatch(Character::isISOControl);
    }

    private static ResolvedPath resolveExisting(Path rootReal, List<String> segments) {
        try {
            Path current = rootReal;
            BasicFileAttributes attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            for (String segment : segments) {
                if (!attrs.isDirectory()) {
                    throw new BusinessException(404, "目标路径不存在");
                }
                current = current.resolve(segment);
                attrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    throw new BusinessException(403, "不允许访问符号链接");
                }
            }
            Path normalized = current.normalize();
            if (!normalized.startsWith(rootReal) || !current.toRealPath().startsWith(rootReal)) {
                throw new BusinessException(403, "禁止访问受控根目录之外的路径");
            }
            String relative = String.join("/", segments);
            return new ResolvedPath(current, attrs, relative);
        } catch (NoSuchFileException e) {
            throw new BusinessException(404, "目标文件或目录不存在", e);
        } catch (IOException e) {
            throw new BusinessException(500, "解析目标路径失败", e);
        }
    }

    private static String computeParentPath(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return null;
        }
        int lastSlash = relativePath.lastIndexOf('/');
        return lastSlash < 0 ? "" : relativePath.substring(0, lastSlash);
    }
}
