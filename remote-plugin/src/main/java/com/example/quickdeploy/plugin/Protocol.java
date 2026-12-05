package com.example.quickdeploy.plugin;

import java.util.ArrayList;
import java.util.List;

/** Wire DTOs deliberately use strings and primitives so the console needs no plugin dependency. */
public final class Protocol {
    private Protocol() {}

    public static final class Request {
        public String action;
        public String projectKey;
        public String deploymentId;
        public String buildId;
        public String artifactPath;
        public String artifactSha256;
        public String deployDir;
        public String kind;
        public int entryPort;
        public String javaBin = "java";
        public List<String> jvmArgs = new ArrayList<>();
        public List<String> appArgs = new ArrayList<>();
        public String readinessPath;
        public boolean consoleSelfUpdate;
        public List<String> trustedProxyAddresses = new ArrayList<>();
        public int startupTimeoutSeconds = 120;
        public int observationSeconds = 10;
        public int drainTimeoutSeconds = 60;
        public int stopTimeoutSeconds = 15;
    }

    public static final class Deployment {
        public String deploymentId;
        public String projectKey;
        public String buildId;
        public String phase;
        public volatile boolean terminal;
        public boolean success;
        public String message;
        public String requestFingerprint;
        public long updatedAt;
    }

    public static final class Instance {
        public String buildId;
        public String kind;
        public String artifactPath;
        public String artifactSha256;
        public String releasePath;
        public String logPath;
        public long pid;
        public long startedAt;
        public int port;
        public boolean uncertain;
        public String handoverSecret;
    }

    public static final class ProjectState {
        public String projectKey;
        public String deployDir;
        public String kind;
        public int entryPort;
        public boolean consoleSelfUpdate;
        public List<String> trustedProxyAddresses = new ArrayList<>();
        public String deploymentId;
        public String phase = "STOPPED";
        public Instance active;
        public Instance candidate;
        public List<Instance> retired = new ArrayList<>();
    }

    public record Status(String projectKey, String buildId, Long pid, String artifactPath,
                         String logPath, int entryPort, boolean running, String deploymentId,
                         String phase, boolean pendingCleanup, String message) {}
}
