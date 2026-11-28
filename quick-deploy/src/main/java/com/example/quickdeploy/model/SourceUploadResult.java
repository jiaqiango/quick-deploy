package com.example.quickdeploy.model;

import java.time.LocalDateTime;

public record SourceUploadResult(
        String projectId,
        String sourceVersion,
        String originalFilename,
        long archiveSizeBytes,
        String sha256,
        int extractedFileCount,
        String extractedSourceDir,
        LocalDateTime uploadedAt
) {
}
