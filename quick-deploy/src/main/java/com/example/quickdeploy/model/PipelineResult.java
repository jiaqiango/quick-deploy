package com.example.quickdeploy.model;

public record PipelineResult(
        SourceUploadResult uploadResult,
        BuildRecord buildRecord,
        RuntimeStatusInfo runtimeStatus
) {
}
