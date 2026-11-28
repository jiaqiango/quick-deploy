package com.example.quickdeploy.model;

public record DatabaseTable(String schema, String name, String type, String previewSql) {}
