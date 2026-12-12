package com.example.quickdeploy.console;

import java.util.List;

enum PluginDefinition {
    DEPLOY("deploy", "远程部署", "/api/projects", List.of("projects.html", "project.html", "project-edit.html")),
    DATABASE("database", "数据库执行", "/api/databases", List.of("databases.html")),
    GIT_MIRROR("git-mirror", "Git 摆渡", "/api/git-mirrors", List.of("git-mirrors.html")),
    FILES("files", "文件传输", "/api/files", List.of("files.html"));

    final String id;
    final String label;
    final String apiPrefix;
    final List<String> pages;

    PluginDefinition(String id, String label, String apiPrefix, List<String> pages) {
        this.id = id;
        this.label = label;
        this.apiPrefix = apiPrefix;
        this.pages = pages;
    }

    String entryPage() {
        return pages.get(0);
    }

    boolean ownsApi(String path) {
        return path.equals(apiPrefix) || path.startsWith(apiPrefix + "/");
    }

    static PluginDefinition byId(String id) {
        for (PluginDefinition definition : values()) {
            if (definition.id.equals(id)) {
                return definition;
            }
        }
        return null;
    }
}
