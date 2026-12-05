package com.example.quickdeploy.service;

import com.example.quickdeploy.model.NodeRuntimeStatus;
import com.example.quickdeploy.model.ProjectConfig;
import com.example.quickdeploy.model.RemoteServerConfig;
import java.nio.file.Path;

/** A release strategy; SSH/LOCAL transport remains independent of the strategy. */
public interface DeploymentPlugin {
    NodeRuntimeStatus deploy(ProjectConfig project, RemoteServerConfig server, String buildId,
                             Path artifact, String jvmOpts, String appArgs);
}
