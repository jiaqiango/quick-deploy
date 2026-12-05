package com.example.quickdeploy.model;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

public class GitMirrorConfig {

    private String mirrorId;
    private String name;
    private String targetRepoUrl;
    private GitAuthConfig targetAuth = new GitAuthConfig();

    /**
     * 自定义摆渡收包目录；留空时默认使用 workspaces/git-mirrors/{mirrorId}/inbox
     */
    private String inboxDir;
    private boolean autoWatchInbox = true;
    private boolean syncTags = true;
    private boolean pruneTargetRefs = true;
    private boolean forcePush = true;
    private List<String> branchIncludePrefixes = new ArrayList<>();
    private List<String> branchExcludePrefixes = new ArrayList<>();
    private EmailRewriteRule emailRewriteRule = new EmailRewriteRule();

    private long lastAppliedSeq = 0;
    private GitSyncStatus lastSyncStatus = GitSyncStatus.IDLE;
    private LocalDateTime lastSyncTime;
    private LocalDateTime lastRebuildTime;
    private String lastSyncError;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getMirrorId() {
        return mirrorId;
    }

    public void setMirrorId(String mirrorId) {
        this.mirrorId = mirrorId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getTargetRepoUrl() {
        return targetRepoUrl;
    }

    public void setTargetRepoUrl(String targetRepoUrl) {
        this.targetRepoUrl = targetRepoUrl;
    }

    public GitAuthConfig getTargetAuth() {
        return targetAuth;
    }

    public void setTargetAuth(GitAuthConfig targetAuth) {
        this.targetAuth = targetAuth != null ? targetAuth : new GitAuthConfig();
    }

    public String getInboxDir() {
        return inboxDir;
    }

    public void setInboxDir(String inboxDir) {
        this.inboxDir = inboxDir;
    }

    public boolean isAutoWatchInbox() {
        return autoWatchInbox;
    }

    public void setAutoWatchInbox(boolean autoWatchInbox) {
        this.autoWatchInbox = autoWatchInbox;
    }

    public boolean isSyncTags() {
        return syncTags;
    }

    public void setSyncTags(boolean syncTags) {
        this.syncTags = syncTags;
    }

    public boolean isPruneTargetRefs() {
        return pruneTargetRefs;
    }

    public void setPruneTargetRefs(boolean pruneTargetRefs) {
        this.pruneTargetRefs = pruneTargetRefs;
    }

    public boolean isForcePush() {
        return forcePush;
    }

    public void setForcePush(boolean forcePush) {
        this.forcePush = forcePush;
    }

    public List<String> getBranchIncludePrefixes() {
        return branchIncludePrefixes;
    }

    public void setBranchIncludePrefixes(List<String> branchIncludePrefixes) {
        this.branchIncludePrefixes = branchIncludePrefixes != null ? branchIncludePrefixes : new ArrayList<>();
    }

    public List<String> getBranchExcludePrefixes() {
        return branchExcludePrefixes;
    }

    public void setBranchExcludePrefixes(List<String> branchExcludePrefixes) {
        this.branchExcludePrefixes = branchExcludePrefixes != null ? branchExcludePrefixes : new ArrayList<>();
    }

    public EmailRewriteRule getEmailRewriteRule() {
        return emailRewriteRule;
    }

    public void setEmailRewriteRule(EmailRewriteRule emailRewriteRule) {
        this.emailRewriteRule = emailRewriteRule != null ? emailRewriteRule : new EmailRewriteRule();
    }

    public long getLastAppliedSeq() {
        return lastAppliedSeq;
    }

    public void setLastAppliedSeq(long lastAppliedSeq) {
        this.lastAppliedSeq = lastAppliedSeq;
    }

    public GitSyncStatus getLastSyncStatus() {
        return lastSyncStatus;
    }

    public void setLastSyncStatus(GitSyncStatus lastSyncStatus) {
        this.lastSyncStatus = lastSyncStatus;
    }

    public LocalDateTime getLastSyncTime() {
        return lastSyncTime;
    }

    public void setLastSyncTime(LocalDateTime lastSyncTime) {
        this.lastSyncTime = lastSyncTime;
    }

    public LocalDateTime getLastRebuildTime() {
        return lastRebuildTime;
    }

    public void setLastRebuildTime(LocalDateTime lastRebuildTime) {
        this.lastRebuildTime = lastRebuildTime;
    }

    public String getLastSyncError() {
        return lastSyncError;
    }

    public void setLastSyncError(String lastSyncError) {
        this.lastSyncError = lastSyncError;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
