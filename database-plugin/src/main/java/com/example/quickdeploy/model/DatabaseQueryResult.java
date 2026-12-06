package com.example.quickdeploy.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

public record DatabaseQueryResult(
        List<Column> columns, List<List<Object>> rows, int rowCount,
        int maxRows, boolean truncated, long elapsedMs,
        @JsonInclude(JsonInclude.Include.NON_NULL) Long affectedRows
) {
    public record Column(String name, String type) {}
}
