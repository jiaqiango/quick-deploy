package com.example.quickdeploy.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class GitSyncManifest {

    private int protocolVersion = 1;
    private String mirrorId;
    private long seq;

    @JsonProperty("isFull")
    private boolean full;

    private boolean hasBundle;
    private String bundleFileName = "changes.bundle";
    private String bundleSha256;
    private String sourceUrl;
    private String createdAt;
    private long commitCount;
    private Map<String, String> refs = new LinkedHashMap<>();

    public int getProtocolVersion() {
        return protocolVersion;
    }

    public void setProtocolVersion(int protocolVersion) {
        this.protocolVersion = protocolVersion;
    }

    public String getMirrorId() {
        return mirrorId;
    }

    public void setMirrorId(String mirrorId) {
        this.mirrorId = mirrorId;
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

    public String getBundleFileName() {
        return bundleFileName;
    }

    public void setBundleFileName(String bundleFileName) {
        this.bundleFileName = bundleFileName;
    }

    public String getBundleSha256() {
        return bundleSha256;
    }

    public void setBundleSha256(String bundleSha256) {
        this.bundleSha256 = bundleSha256;
    }

    public String getSourceUrl() {
        return sourceUrl;
    }

    public void setSourceUrl(String sourceUrl) {
        this.sourceUrl = sourceUrl;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public long getCommitCount() {
        return commitCount;
    }

    public void setCommitCount(long commitCount) {
        this.commitCount = commitCount;
    }

    public Map<String, String> getRefs() {
        return refs;
    }

    public void setRefs(Map<String, String> refs) {
        this.refs = refs != null ? refs : new LinkedHashMap<>();
    }
}
