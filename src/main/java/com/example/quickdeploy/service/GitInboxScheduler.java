package com.example.quickdeploy.service;

import com.example.quickdeploy.config.ConsoleHandover;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.GitMirrorConfig;
import com.example.quickdeploy.model.GitSyncRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class GitInboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(GitInboxScheduler.class);

    private final DeployProperties properties;
    private final GitMirrorService gitMirrorService;
    private final ConsoleHandover handover;

    public GitInboxScheduler(DeployProperties properties, GitMirrorService gitMirrorService) {
        this(properties, gitMirrorService, new ConsoleHandover(properties));
    }

    @Autowired
    public GitInboxScheduler(DeployProperties properties,
                             GitMirrorService gitMirrorService,
                             ConsoleHandover handover) {
        this.properties = properties;
        this.gitMirrorService = gitMirrorService;
        this.handover = handover;
    }

    @Scheduled(fixedDelayString = "${quick-deploy.git-inbox-scan-interval-ms:10000}")
    public void scanAllMirrorInboxes() {
        if (!properties.isGitInboxScanEnabled() || !handover.beginScheduled()) {
            return;
        }
        try {
            List<GitMirrorConfig> mirrors = gitMirrorService.listMirrors();
            for (GitMirrorConfig mirror : mirrors) {
                if (!mirror.isAutoWatchInbox()) {
                    continue;
                }
                try {
                    List<GitSyncRecord> imported = gitMirrorService.tryScanInboxIfIdle(mirror.getMirrorId());
                    if (!imported.isEmpty()) {
                        log.info("Auto-imported {} git sync packet(s) for mirror [{}]",
                                imported.size(), mirror.getMirrorId());
                    }
                } catch (Exception e) {
                    log.warn("Auto inbox scan failed for mirror [{}]: {}", mirror.getMirrorId(), e.getMessage());
                }
            }
        } finally {
            handover.finishScheduled();
        }
    }
}
