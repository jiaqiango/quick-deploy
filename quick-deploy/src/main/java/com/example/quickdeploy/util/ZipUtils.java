package com.example.quickdeploy.util;

import com.example.quickdeploy.common.BusinessException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class ZipUtils {

    private ZipUtils() {
    }

    /**
     * 安全解压 ZIP 文件到目标目录（包含 Zip-Slip 路径穿越防护与单层顶层目录自动剥离）
     *
     * @param zipFile   ZIP 文件路径
     * @param targetDir 目标解压目录
     * @return 解压出的文件数量
     */
    public static int extractZipSafely(Path zipFile, Path targetDir) throws IOException {
        cleanDirectory(targetDir);
        Files.createDirectories(targetDir);

        Path normalizedTargetDir = targetDir.toAbsolutePath().normalize();
        int fileCount = 0;

        try (InputStream fis = Files.newInputStream(zipFile);
             ZipInputStream zis = new ZipInputStream(fis)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.contains("__MACOSX") || entryName.endsWith(".DS_Store")) {
                    zis.closeEntry();
                    continue;
                }

                Path resolvedPath = normalizedTargetDir.resolve(entryName).normalize();
                // Zip-Slip 漏洞防护
                if (!resolvedPath.startsWith(normalizedTargetDir)) {
                    throw new BusinessException(400, "Illegal zip entry (Zip-Slip detected): " + entry.getName());
                }

                if (entry.isDirectory()) {
                    Files.createDirectories(resolvedPath);
                } else {
                    if (resolvedPath.getParent() != null) {
                        Files.createDirectories(resolvedPath.getParent());
                    }
                    Files.copy(zis, resolvedPath, StandardCopyOption.REPLACE_EXISTING);
                    fileCount++;
                }
                zis.closeEntry();
            }
        }

        // 如果压缩包最外层套了一层单目录（例如 project-main/pom.xml 或 dist/index.html），自动提升到 targetDir 根目录
        unwrapSingleRootDirectoryIfNeeded(normalizedTargetDir);
        return fileCount;
    }

    /**
     * 将指定目录内的所有文件打包为标准 ZIP 文件（不包含顶层目录自身，解压后直接是目录内文件）
     *
     * @param sourceDir     源目录
     * @param targetZipFile 目标生成的 ZIP 路径
     * @return 打包进 ZIP 的文件数量
     */
    public static int createZipFromDirectory(Path sourceDir, Path targetZipFile) throws IOException {
        Path normalizedRoot = sourceDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalizedRoot)) {
            throw new BusinessException(400, "Source directory for zipping does not exist: " + normalizedRoot);
        }
        if (targetZipFile.getParent() != null) {
            Files.createDirectories(targetZipFile.getParent());
        }

        List<Path> allFiles;
        try (Stream<Path> walk = Files.walk(normalizedRoot)) {
            allFiles = walk.filter(Files::isRegularFile).toList();
        }

        try (OutputStream fos = Files.newOutputStream(targetZipFile);
             ZipOutputStream zos = new ZipOutputStream(fos)) {
            for (Path file : allFiles) {
                String entryName = normalizedRoot.relativize(file).toString().replace('\\', '/');
                ZipEntry zipEntry = new ZipEntry(entryName);
                zos.putNextEntry(zipEntry);
                Files.copy(file, zos);
                zos.closeEntry();
            }
        }
        return allFiles.size();
    }

    private static void unwrapSingleRootDirectoryIfNeeded(Path targetDir) throws IOException {
        // 如果根目录已经有构建描述文件或前端入口 index.html，则无需剥离
        if (Files.exists(targetDir.resolve("pom.xml"))
                || Files.exists(targetDir.resolve("build.gradle"))
                || Files.exists(targetDir.resolve("build.gradle.kts"))
                || Files.exists(targetDir.resolve("index.html"))) {
            return;
        }

        List<Path> children;
        try (Stream<Path> stream = Files.list(targetDir)) {
            children = stream.toList();
        }

        if (children.size() == 1 && Files.isDirectory(children.get(0))) {
            Path singleSubDir = children.get(0);
            Path tempMoveDir = targetDir.getParent().resolve(targetDir.getFileName().toString() + "_unwrap_tmp");
            cleanDirectory(tempMoveDir);
            Files.move(singleSubDir, tempMoveDir, StandardCopyOption.REPLACE_EXISTING);
            cleanDirectory(targetDir);
            Files.move(tempMoveDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static void cleanDirectory(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
        }
    }

    public static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream is = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = is.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
