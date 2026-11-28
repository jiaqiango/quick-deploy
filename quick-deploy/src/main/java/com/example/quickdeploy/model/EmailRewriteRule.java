package com.example.quickdeploy.model;

import java.util.LinkedHashMap;
import java.util.Map;

public class EmailRewriteRule {

    /**
     * 精确邮箱映射（Key 为源邮箱，不区分大小写；Value 为目标邮箱与可选姓名）
     */
    private Map<String, EmailIdentity> exactEmailMap = new LinkedHashMap<>();

    /**
     * 域名映射（Key 为源域名如 ext.com，Value 为目标域名如 corp.internal）
     */
    private Map<String, String> domainMap = new LinkedHashMap<>();

    /**
     * 未命中 exactEmailMap 与 domainMap 时的兜底策略
     */
    private FallbackEmailMode fallbackMode = FallbackEmailMode.KEEP;

    private String fallbackDomain;
    private String fallbackEmail;
    private String fallbackName;

    private boolean rewriteAuthor = true;
    private boolean rewriteCommitter = true;
    private boolean rewriteTagger = true;
    private boolean rewriteTrailers = false;

    public Map<String, EmailIdentity> getExactEmailMap() {
        return exactEmailMap;
    }

    public void setExactEmailMap(Map<String, EmailIdentity> exactEmailMap) {
        this.exactEmailMap = exactEmailMap != null ? exactEmailMap : new LinkedHashMap<>();
    }

    public Map<String, String> getDomainMap() {
        return domainMap;
    }

    public void setDomainMap(Map<String, String> domainMap) {
        this.domainMap = domainMap != null ? domainMap : new LinkedHashMap<>();
    }

    public FallbackEmailMode getFallbackMode() {
        return fallbackMode;
    }

    public void setFallbackMode(FallbackEmailMode fallbackMode) {
        this.fallbackMode = fallbackMode != null ? fallbackMode : FallbackEmailMode.KEEP;
    }

    public String getFallbackDomain() {
        return fallbackDomain;
    }

    public void setFallbackDomain(String fallbackDomain) {
        this.fallbackDomain = fallbackDomain;
    }

    public String getFallbackEmail() {
        return fallbackEmail;
    }

    public void setFallbackEmail(String fallbackEmail) {
        this.fallbackEmail = fallbackEmail;
    }

    public String getFallbackName() {
        return fallbackName;
    }

    public void setFallbackName(String fallbackName) {
        this.fallbackName = fallbackName;
    }

    public boolean isRewriteAuthor() {
        return rewriteAuthor;
    }

    public void setRewriteAuthor(boolean rewriteAuthor) {
        this.rewriteAuthor = rewriteAuthor;
    }

    public boolean isRewriteCommitter() {
        return rewriteCommitter;
    }

    public void setRewriteCommitter(boolean rewriteCommitter) {
        this.rewriteCommitter = rewriteCommitter;
    }

    public boolean isRewriteTagger() {
        return rewriteTagger;
    }

    public void setRewriteTagger(boolean rewriteTagger) {
        this.rewriteTagger = rewriteTagger;
    }

    public boolean isRewriteTrailers() {
        return rewriteTrailers;
    }

    public void setRewriteTrailers(boolean rewriteTrailers) {
        this.rewriteTrailers = rewriteTrailers;
    }
}
