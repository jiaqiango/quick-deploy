package com.example.quickdeploy.service;

import com.example.quickdeploy.config.GitProperties;
import com.example.quickdeploy.model.GitMirrorConfig;
import com.example.quickdeploy.model.GitSyncRecord;
import com.example.quickdeploy.spi.PluginWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class GitInboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(GitInboxScheduler.class);

    private final GitProperties properties;
    private final GitMirrorService gitMirrorService;
    private final PluginWork work;

    public GitInboxScheduler(GitProperties properties, GitMirrorService gitMirrorService, PluginWork work) {
        this.properties = properties;
        this.gitMirrorService = gitMirrorService;
        this.work = work;
    }

    @Scheduled(fixedDelayString = "${quick-deploy.git-inbox-scan-interval-ms:10000}")
    public void scanAllMirrorInboxes() {
        if (properties.isGitInboxScanEnabled()) {
            work.runScheduled(this::scanInboxes);
        }
    }

    private void scanInboxes() {
        for (GitMirrorConfig mirror : gitMirrorService.listMirrors()) {
            if (!mirror.isAutoWatchInbox()) {
                continue;
            }
            try {
                List<GitSyncRecord> imported = gitMirrorService.tryScanInboxIfIdle(mirror.getMirrorId());
                if (!imported.isEmpty()) {
                    log.info("Auto-imported {} git sync packet(s) for mirror [{}]", imported.size(), mirror.getMirrorId());
                }
            } catch (Exception e) {
                log.warn("Auto inbox scan failed for mirror [{}]: {}", mirror.getMirrorId(), e.getMessage());
            }
        }
    }
}
