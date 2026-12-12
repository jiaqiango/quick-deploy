package com.example.quickdeploy.model;

import java.time.Instant;

/**
 * Metadata for a file or directory under the controlled transfer root.
 */
public record FileEntry(
        String name,
        String path,
        boolean directory,
        long sizeBytes,
        Instant modifiedAt
) {
}
