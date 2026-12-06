package com.example.quickdeploy.util;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.RuntimeLogFile;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class NodeLogFiles {
    private NodeLogFiles() {
    }

    static List<RuntimeLogFile> listLocal(Path directory) throws IOException {
        try {
            if (!localAttributes(directory).isDirectory()) {
                return List.of();
            }
        } catch (NoSuchFileException e) {
            return List.of();
        }

        List<RuntimeLogFile> files = new ArrayList<>();
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return dir.equals(directory) || isFileName(dir.getFileName().toString())
                        ? FileVisitResult.CONTINUE : FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && isFileName(file.getFileName().toString())) {
                    files.add(new RuntimeLogFile(directory.relativize(file).toString(), attrs.size(),
                            attrs.lastModifiedTime().toInstant()));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return files;
    }

    static void downloadLocal(Path directory, String path, OutputStream output) throws IOException {
        List<String> segments = filePath(path);
        try {
            Path file = directory;
            BasicFileAttributes attrs = localAttributes(file);
            for (String segment : segments) {
                if (!attrs.isDirectory()) {
                    throw missingLog();
                }
                file = file.resolve(segment);
                attrs = localAttributes(file);
            }
            if (!attrs.isRegularFile()) {
                throw missingLog();
            }
            try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                copyLog(input, output, attrs.size());
            }
        } catch (NoSuchFileException e) {
            throw missingLog();
        }
    }

    static List<RuntimeLogFile> listSftp(Session session, String directory, int connectTimeoutMs,
                                        long timeoutSeconds) throws IOException {
        return withSftp(session, connectTimeoutMs, timeoutSeconds, sftp -> {
            String root = quoteSftpPath(directory);
            try {
                if (!sftp.lstat(root).isDir()) {
                    return List.of();
                }
            } catch (SftpException e) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                    return List.of();
                }
                throw e;
            }
            List<RuntimeLogFile> files = new ArrayList<>();
            listSftpDirectory(sftp, root, "", files);
            return files;
        });
    }

    static void downloadSftp(Session session, String directory, String path, OutputStream output,
                             int connectTimeoutMs, long timeoutSeconds) throws IOException {
        List<String> segments = filePath(path);
        withSftp(session, connectTimeoutMs, timeoutSeconds, sftp -> {
            String file = quoteSftpPath(directory);
            SftpATTRS attrs = sftp.lstat(file);
            for (String segment : segments) {
                if (!attrs.isDir()) {
                    throw missingLog();
                }
                file += "/" + quoteSftpPath(segment);
                attrs = sftp.lstat(file);
            }
            if (!attrs.isReg()) {
                throw missingLog();
            }
            try (InputStream input = sftp.get(file)) {
                copyLog(input, output, attrs.getSize());
            }
            return null;
        });
    }

    private static <T> T withSftp(Session session, int connectTimeoutMs, long timeoutSeconds,
                                  SftpOperation<T> operation) throws IOException {
        ChannelSftp sftp = null;
        try {
            int idleTimeoutMs = (int) Math.min(Integer.MAX_VALUE, TimeUnit.SECONDS.toMillis(Math.max(5, timeoutSeconds)));
            session.setTimeout(idleTimeoutMs);
            session.setServerAliveCountMax(0);
            sftp = (ChannelSftp) session.openChannel("sftp");
            sftp.connect(connectTimeoutMs);
            return operation.run(sftp);
        } catch (SftpException e) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                throw missingLog();
            }
            throw new BusinessException(502, "读取远程日志失败（" + e.getMessage() + "）", e);
        } catch (JSchException e) {
            throw new BusinessException(502, "无法建立远程日志读取通道（" + e.getMessage() + "）", e);
        } finally {
            if (sftp != null) {
                sftp.disconnect();
            }
        }
    }

    private static void listSftpDirectory(ChannelSftp sftp, String directory, String prefix,
                                          List<RuntimeLogFile> files) throws SftpException {
        for (ChannelSftp.LsEntry entry : sftp.ls(directory)) {
            String filename = entry.getFilename();
            if (!isFileName(filename)) {
                continue;
            }
            SftpATTRS attrs = entry.getAttrs();
            if (attrs.isDir()) {
                listSftpDirectory(sftp, directory + "/" + quoteSftpPath(filename), prefix + filename + "/", files);
            } else if (attrs.isReg()) {
                files.add(new RuntimeLogFile(prefix + filename, attrs.getSize(),
                        Instant.ofEpochSecond(Integer.toUnsignedLong(attrs.getMTime()))));
            }
        }
    }

    private static BasicFileAttributes localAttributes(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static List<String> filePath(String path) {
        List<String> segments = List.of(path.split("/", -1));
        if (segments.stream().anyMatch(segment -> !isFileName(segment))) {
            throw new BusinessException(400, "无效的日志文件路径");
        }
        return segments;
    }

    private static boolean isFileName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..")
                && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }

    private static String quoteSftpPath(String path) {
        return path.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
    }

    private static void copyLog(InputStream input, OutputStream output, long remaining) throws IOException {
        // Read only the bytes present when the download started, even if the application continues to append.
        byte[] buffer = new byte[32 * 1024];
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (read < 0) {
                break;
            }
            output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    private static BusinessException missingLog() {
        return new BusinessException(404, "日志文件已不存在或不可用，请刷新文件列表");
    }

    @FunctionalInterface
    private interface SftpOperation<T> {
        T run(ChannelSftp sftp) throws SftpException, IOException;
    }
}
