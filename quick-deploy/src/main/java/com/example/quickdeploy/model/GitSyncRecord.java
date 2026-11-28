package com.example.quickdeploy.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.LocalDateTime;

public class GitSyncRecord {

    private String syncId;
    private String mirrorId;
    private String action; // IMPORT | REBUILD
    private long seq;

    @JsonProperty("isFull")
    private boolean full;

    private boolean hasBundle;
    private String sourceFileName;
    private int rewrittenCommits;
    private int rewrittenTags;
    private int targetBranches;
    private int targetTags;
    private int pushedRefs;
    private int deletedRemoteRefs;
    private GitSyncStatus status = GitSyncStatus.IDLE;
    private String errorMessage;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private long durationMillis;
    private String logFilePath;

    public String getSyncId() {
        return syncId;
    }

    public void setSyncId(String syncId) {
        this.syncId = syncId;
    }

    public String getMirrorId() {
        return mirrorId;
    }

    public void setMirrorId(String mirrorId) {
        this.mirrorId = mirrorId;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public long getSeq() {
        return seq;
    }

    public void setSeq(long seq) {
        this.seq = seq;
    }

    @JsonProperty("isFull")
    public boolean isFull() {
        return full;
    }

    @JsonProperty("isFull")
    public void setFull(boolean full) {
        this.full = full;
    }

    public boolean isHasBundle() {
        return hasBundle;
    }

    public void setHasBundle(boolean hasBundle) {
        this.hasBundle = hasBundle;
    }

    public String getSourceFileName() {
        return sourceFileName;
    }

    public void setSourceFileName(String sourceFileName) {
        this.sourceFileName = sourceFileName;
    }

    public int getRewrittenCommits() {
        return rewrittenCommits;
    }

    public void setRewrittenCommits(int rewrittenCommits) {
        this.rewrittenCommits = rewrittenCommits;
    }

    public int getRewrittenTags() {
        return rewrittenTags;
    }

    public void setRewrittenTags(int rewrittenTags) {
        this.rewrittenTags = rewrittenTags;
    }

    public int getTargetBranches() {
        return targetBranches;
    }

    public void setTargetBranches(int targetBranches) {
        this.targetBranches = targetBranches;
    }

    public int getTargetTags() {
        return targetTags;
    }

    public void setTargetTags(int targetTags) {
        this.targetTags = targetTags;
    }

    public int getPushedRefs() {
        return pushedRefs;
    }

    public void setPushedRefs(int pushedRefs) {
        this.pushedRefs = pushedRefs;
    }

    public int getDeletedRemoteRefs() {
        return deletedRemoteRefs;
    }

    public void setDeletedRemoteRefs(int deletedRemoteRefs) {
        this.deletedRemoteRefs = deletedRemoteRefs;
    }

    public GitSyncStatus getStatus() {
        return status;
    }

    public void setStatus(GitSyncStatus status) {
        this.status = status;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public LocalDateTime getStartTime() {
        return startTime;
    }

    public void setStartTime(LocalDateTime startTime) {
        this.startTime = startTime;
    }

    public LocalDateTime getEndTime() {
        return endTime;
    }

    public void setEndTime(LocalDateTime endTime) {
        this.endTime = endTime;
    }

    public long getDurationMillis() {
        return durationMillis;
    }

    public void setDurationMillis(long durationMillis) {
        this.durationMillis = durationMillis;
    }

    public String getLogFilePath() {
        return logFilePath;
    }

    public void setLogFilePath(String logFilePath) {
        this.logFilePath = logFilePath;
    }
}
