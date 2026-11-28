package com.example.quickdeploy.model;

import java.util.List;

public record DatabaseQueryResult(
        List<Column> columns, List<List<Object>> rows, int rowCount,
        int maxRows, boolean truncated, long elapsedMs
) {
    public record Column(String name, String type) {}
}
