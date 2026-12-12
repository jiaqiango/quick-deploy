package com.example.quickdeploy.model;

import java.util.List;

/**
 * Directory listing response payload.
 */
public record FileDirectoryListing(
        String currentPath,
        String parentPath,
        String rootPath,
        long maxFileSizeBytes,
        boolean truncated,
        List<FileEntry> entries
) {
}
