package com.example.quickdeploy.model;

import java.time.Instant;

public record RuntimeLogFile(String path, long sizeBytes, Instant modifiedAt) {
}
