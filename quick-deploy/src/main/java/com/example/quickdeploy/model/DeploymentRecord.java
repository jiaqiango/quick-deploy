package com.example.quickdeploy.model;

import java.time.LocalDateTime;

/** Durable control-plane copy of a node's independently executing release task. */
public class DeploymentRecord {
    public String deploymentId;
    public String projectId;
    public String serverId;
    public String buildId;
    public String phase;
    public boolean terminal;
    public boolean success;
    public String message;
    public LocalDateTime startedAt;
    public LocalDateTime updatedAt;
}
