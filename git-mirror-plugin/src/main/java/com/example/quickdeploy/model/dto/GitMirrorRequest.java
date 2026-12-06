package com.example.quickdeploy.model.dto;

import com.example.quickdeploy.model.EmailRewriteRule;
import com.example.quickdeploy.model.GitAuthConfig;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.util.ArrayList;
import java.util.List;

public class GitMirrorRequest {

    @NotBlank(message = "mirrorId cannot be blank")
    @Pattern(regexp = "^[a-zA-Z0-9_-]{2,64}$", message = "mirrorId must be 2-64 characters of letters, digits, underscore or hyphen")
    private String mirrorId;

    @NotBlank(message = "name cannot be blank")
    private String name;

    @NotBlank(message = "targetRepoUrl cannot be blank")
    private String targetRepoUrl;

    private GitAuthConfig targetAuth = new GitAuthConfig();
    private String inboxDir;
    private Boolean autoWatchInbox = true;
    private Boolean syncTags = true;
    private Boolean pruneTargetRefs = true;
    private Boolean forcePush = true;
    private List<String> branchIncludePrefixes = new ArrayList<>();
    private List<String> branchExcludePrefixes = new ArrayList<>();
    private EmailRewriteRule emailRewriteRule = new EmailRewriteRule();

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
        this.targetAuth = targetAuth;
    }

    public String getInboxDir() {
        return inboxDir;
    }

    public void setInboxDir(String inboxDir) {
        this.inboxDir = inboxDir;
    }

    public Boolean getAutoWatchInbox() {
        return autoWatchInbox;
    }

    public void setAutoWatchInbox(Boolean autoWatchInbox) {
        this.autoWatchInbox = autoWatchInbox;
    }

    public Boolean getSyncTags() {
        return syncTags;
    }

    public void setSyncTags(Boolean syncTags) {
        this.syncTags = syncTags;
    }

    public Boolean getPruneTargetRefs() {
        return pruneTargetRefs;
    }

    public void setPruneTargetRefs(Boolean pruneTargetRefs) {
        this.pruneTargetRefs = pruneTargetRefs;
    }

    public Boolean getForcePush() {
        return forcePush;
    }

    public void setForcePush(Boolean forcePush) {
        this.forcePush = forcePush;
    }

    public List<String> getBranchIncludePrefixes() {
        return branchIncludePrefixes;
    }

    public void setBranchIncludePrefixes(List<String> branchIncludePrefixes) {
        this.branchIncludePrefixes = branchIncludePrefixes;
    }

    public List<String> getBranchExcludePrefixes() {
        return branchExcludePrefixes;
    }

    public void setBranchExcludePrefixes(List<String> branchExcludePrefixes) {
        this.branchExcludePrefixes = branchExcludePrefixes;
    }

    public EmailRewriteRule getEmailRewriteRule() {
        return emailRewriteRule;
    }

    public void setEmailRewriteRule(EmailRewriteRule emailRewriteRule) {
        this.emailRewriteRule = emailRewriteRule;
    }
}
