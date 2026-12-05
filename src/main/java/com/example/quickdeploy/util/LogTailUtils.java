package com.example.quickdeploy.util;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class LogTailUtils {

    private LogTailUtils() {
    }

    /**
     * 高效读取日志文件末尾 N 行（使用 RandomAccessFile 倒序读取，避免大文件 OOM）
     */
    public static List<String> tailLines(Path logFile, int maxLines) throws IOException {
        if (logFile == null || !Files.exists(logFile)) {
            return Collections.emptyList();
        }
        int targetLines = Math.max(1, Math.min(maxLines, 5000));
        List<String> result = new ArrayList<>();

        try (RandomAccessFile raf = new RandomAccessFile(logFile.toFile(), "r")) {
            long fileLength = raf.length();
            if (fileLength == 0) {
                return Collections.emptyList();
            }

            long pointer = fileLength - 1;
            int linesRead = 0;
            java.io.ByteArrayOutputStream lineBuffer = new java.io.ByteArrayOutputStream(256);

            while (pointer >= 0 && linesRead < targetLines) {
                raf.seek(pointer);
                int readByte = raf.readByte();
                if (readByte == '\n') {
                    if (pointer < fileLength - 1 || lineBuffer.size() > 0) {
                        result.add(reverseBytesToUtf8(lineBuffer.toByteArray()));
                        lineBuffer.reset();
                        linesRead++;
                    }
                } else if (readByte != '\r') {
                    lineBuffer.write(readByte);
                }
                pointer--;
            }

            if (lineBuffer.size() > 0 && linesRead < targetLines) {
                result.add(reverseBytesToUtf8(lineBuffer.toByteArray()));
            }
        }

        Collections.reverse(result);
        return result;
    }

    private static String reverseBytesToUtf8(byte[] reversed) {
        byte[] normal = new byte[reversed.length];
        for (int i = 0; i < reversed.length; i++) {
            normal[i] = reversed[reversed.length - 1 - i];
        }
        return new String(normal, StandardCharsets.UTF_8);
    }
}
