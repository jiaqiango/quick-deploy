package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.GitAuthConfig;
import com.example.quickdeploy.model.GitAuthType;
import com.example.quickdeploy.model.GitMirrorConfig;
import com.example.quickdeploy.model.GitSyncManifest;
import com.example.quickdeploy.model.GitSyncRecord;
import com.example.quickdeploy.model.GitSyncStatus;
import com.example.quickdeploy.model.dto.GitMirrorRequest;
import com.example.quickdeploy.repository.GitMirrorRepository;
import com.example.quickdeploy.util.LogTailUtils;
import com.example.quickdeploy.util.ZipUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

@Service
public class GitMirrorService {

    private static final Logger log = LoggerFactory.getLogger(GitMirrorService.class);
    private static final DateTimeFormatter SYNC_ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS");

    private final GitMirrorRepository mirrorRepository;
    private final JGitRepositoryClient gitClient;
    private final GitEmailRewriteEngine rewriteEngine;
    private final ObjectMapper objectMapper;

    public GitMirrorService(
            GitMirrorRepository mirrorRepository,
            JGitRepositoryClient gitClient,
            GitEmailRewriteEngine rewriteEngine,
            ObjectMapper objectMapper
    ) {
        this.mirrorRepository = mirrorRepository;
        this.gitClient = gitClient;
        this.rewriteEngine = rewriteEngine;
        this.objectMapper = objectMapper;
    }

    public GitMirrorConfig saveOrUpdateMirror(GitMirrorRequest request) {
        validateAuth(request.getTargetAuth());

        GitMirrorConfig config = mirrorRepository.findMirror(request.getMirrorId())
                .orElseGet(() -> {
                    GitMirrorConfig created = new GitMirrorConfig();
                    created.setMirrorId(request.getMirrorId());
                    created.setCreatedAt(LocalDateTime.now());
                    return created;
                });

        config.setName(request.getName().trim());
        config.setTargetRepoUrl(request.getTargetRepoUrl().trim());
        config.setTargetAuth(request.getTargetAuth() != null ? request.getTargetAuth() : new GitAuthConfig());
        config.setInboxDir(StringUtils.hasText(request.getInboxDir()) ? request.getInboxDir().trim() : null);
        config.setAutoWatchInbox(!Boolean.FALSE.equals(request.getAutoWatchInbox()));
        config.setSyncTags(!Boolean.FALSE.equals(request.getSyncTags()));
        config.setPruneTargetRefs(!Boolean.FALSE.equals(request.getPruneTargetRefs()));
        config.setForcePush(!Boolean.FALSE.equals(request.getForcePush()));
        config.setBranchIncludePrefixes(request.getBranchIncludePrefixes());
        config.setBranchExcludePrefixes(request.getBranchExcludePrefixes());
        config.setEmailRewriteRule(request.getEmailRewriteRule());
        config.setUpdatedAt(LocalDateTime.now());

        mirrorRepository.saveMirror(config);
        mirrorRepository.appendLog(config.getMirrorId(), "Mirror configuration saved. target=" + config.getTargetRepoUrl());
        return config;
    }

    public GitMirrorConfig getMirror(String mirrorId) {
        return mirrorRepository.getMirrorOrThrow(mirrorId);
    }

    public List<GitMirrorConfig> listMirrors() {
        return mirrorRepository.listMirrors();
    }

    public List<GitSyncRecord> listRecords(String mirrorId) {
        mirrorRepository.getMirrorOrThrow(mirrorId);
        return mirrorRepository.listSyncRecords(mirrorId);
    }

    public List<String> tailLogs(String mirrorId, int lines) {
        mirrorRepository.getMirrorOrThrow(mirrorId);
        try {
            return LogTailUtils.tailLines(mirrorRepository.getSyncLogFile(mirrorId), lines);
        } catch (IOException e) {
            throw new BusinessException(500, "Failed to read git mirror log: " + e.getMessage(), e);
        }
    }

    public GitSyncRecord importUploadedPacket(String mirrorId, MultipartFile file) {
        GitMirrorConfig config = mirrorRepository.getMirrorOrThrow(mirrorId);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "Uploaded git sync packet cannot be empty");
        }
        String origName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "sync-packet.zip";
        if (!origName.toLowerCase().endsWith(".zip")) {
            throw new BusinessException(400, "Only .zip git sync packets are supported (received: " + origName + ")");
        }

        Path tmpDir = mirrorRepository.getTempDir(mirrorId);
        Path tempZip = null;
        try {
            Files.createDirectories(tmpDir);
            tempZip = Files.createTempFile(tmpDir, "upload-", ".zip");
            Files.copy(file.getInputStream(), tempZip, StandardCopyOption.REPLACE_EXISTING);

            GitSyncRecord record = importPacketInternal(config.getMirrorId(), tempZip, origName);
            Path archived = mirrorRepository.getProcessedDir(mirrorId).resolve(sanitizeFilename(origName));
            Files.move(tempZip, archived, StandardCopyOption.REPLACE_EXISTING);
            tempZip = null;
            return record;
        } catch (BusinessException e) {
            archiveFailedTempZip(mirrorId, tempZip, origName);
            throw e;
        } catch (IOException e) {
            archiveFailedTempZip(mirrorId, tempZip, origName);
            throw new BusinessException(500, "Failed to handle uploaded sync packet: " + e.getMessage(), e);
        } finally {
            if (tempZip != null) {
                try {
                    Files.deleteIfExists(tempZip);
                } catch (IOException ignored) {
                }
            }
        }
    }

    public List<GitSyncRecord> scanInbox(String mirrorId) {
        return scanInboxInternal(mirrorId, false);
    }

    public List<GitSyncRecord> tryScanInboxIfIdle(String mirrorId) {
        return scanInboxInternal(mirrorId, true);
    }

    private List<GitSyncRecord> scanInboxInternal(String mirrorId, boolean skipIfBusy) {
        GitMirrorConfig config = mirrorRepository.getMirrorOrThrow(mirrorId);
        ReentrantLock lock = mirrorRepository.getMirrorLock(mirrorId);
        if (!lock.tryLock()) {
            if (skipIfBusy) {
                return List.of();
            }
            throw new BusinessException(409, "Git mirror [" + mirrorId + "] is currently busy");
        }

        try {
            Path inbox = mirrorRepository.resolveInboxDir(config);
            if (!Files.isDirectory(inbox)) {
                return List.of();
            }

            List<Path> pendingZips;
            try (Stream<Path> files = Files.list(inbox)) {
                pendingZips = files
                        .filter(Files::isRegularFile)
                        .filter(p -> {
                            String n = p.getFileName().toString().toLowerCase();
                            return n.endsWith(".zip") && !n.endsWith(".tmp") && !n.endsWith(".part");
                        })
                        .sorted(Comparator.comparingLong(GitMirrorService::extractSeqSortKey)
                                .thenComparing(p -> p.getFileName().toString()))
                        .toList();
            } catch (IOException e) {
                throw new BusinessException(500, "Failed to scan inbox directory: " + e.getMessage(), e);
            }

            List<GitSyncRecord> results = new ArrayList<>();
            for (Path zipPath : pendingZips) {
                String fileName = zipPath.getFileName().toString();
                try {
                    GitSyncRecord rec = importPacketInternal(mirrorId, zipPath, fileName);
                    Files.createDirectories(mirrorRepository.getProcessedDir(mirrorId));
                    Files.move(zipPath, mirrorRepository.getProcessedDir(mirrorId).resolve(fileName),
                            StandardCopyOption.REPLACE_EXISTING);
                    results.add(rec);
                } catch (Exception e) {
                    try {
                        Files.createDirectories(mirrorRepository.getFailedDir(mirrorId));
                        Files.move(zipPath, mirrorRepository.getFailedDir(mirrorId).resolve(fileName),
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException ignored) {
                    }
                    throw (e instanceof BusinessException be)
                            ? be
                            : new BusinessException(500, "Failed importing inbox file [" + fileName + "]: " + e.getMessage(), e);
                }
            }
            return results;
        } finally {
            lock.unlock();
        }
    }

    public GitSyncRecord rebuildMirror(String mirrorId) {
        mirrorRepository.getMirrorOrThrow(mirrorId);
        ReentrantLock lock = mirrorRepository.getMirrorLock(mirrorId);
        if (!lock.tryLock()) {
            throw new BusinessException(409, "Git mirror [" + mirrorId + "] is currently busy");
        }

        GitSyncRecord record = new GitSyncRecord();
        record.setSyncId("s" + LocalDateTime.now().format(SYNC_ID_FMT));
        record.setMirrorId(mirrorId);
        record.setAction("REBUILD");
        record.setStatus(GitSyncStatus.RUNNING);
        record.setStartTime(LocalDateTime.now());
        record.setLogFilePath(mirrorRepository.getSyncLogFile(mirrorId).toString());

        try {
            GitMirrorConfig config = mirrorRepository.getMirrorOrThrow(mirrorId);
            gitClient.ensureBareRepo(mirrorRepository.getBareRepoDir(mirrorId));
            record.setSeq(config.getLastAppliedSeq());

            mirrorRepository.appendLog(mirrorId, "Starting full email-rewrite rebuild from refs/upstream/* ...");
            RewritePushSummary summary = rewriteAndPush(config, false);

            record.setRewrittenCommits(summary.rewrittenCommits());
            record.setRewrittenTags(summary.rewrittenTags());
            record.setTargetBranches(summary.targetBranches());
            record.setTargetTags(summary.targetTags());
            record.setPushedRefs(summary.pushedRefs());
            record.setDeletedRemoteRefs(summary.deletedRemoteRefs());
            record.setStatus(GitSyncStatus.SUCCESS);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMillis(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            mirrorRepository.saveSyncRecord(record);

            config.setLastSyncStatus(GitSyncStatus.SUCCESS);
            config.setLastRebuildTime(record.getEndTime());
            config.setLastSyncError(null);
            config.setUpdatedAt(LocalDateTime.now());
            mirrorRepository.saveMirror(config);

            mirrorRepository.appendLog(mirrorId, String.format(
                    "Rebuild finished: commits=%d, tags=%d, pushedRefs=%d, deletedRemoteRefs=%d, elapsed=%dms",
                    summary.rewrittenCommits(), summary.rewrittenTags(), summary.pushedRefs(),
                    summary.deletedRemoteRefs(), record.getDurationMillis()));
            return record;
        } catch (Exception e) {
            record.setStatus(GitSyncStatus.FAILED);
            record.setErrorMessage(e.getMessage());
            record.setEndTime(LocalDateTime.now());
            record.setDurationMillis(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            mirrorRepository.saveSyncRecord(record);

            GitMirrorConfig config = mirrorRepository.getMirrorOrThrow(mirrorId);
            config.setLastSyncStatus(GitSyncStatus.FAILED);
            config.setLastSyncError(e.getMessage());
            config.setUpdatedAt(LocalDateTime.now());
            mirrorRepository.saveMirror(config);
            mirrorRepository.appendLog(mirrorId, "Rebuild FAILED: " + e.getMessage());

            throw (e instanceof BusinessException be)
                    ? be
                    : new BusinessException(500, "Rebuild failed: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    private GitSyncRecord importPacketInternal(String mirrorId, Path zipPath, String displayFileName) {
        ReentrantLock lock = mirrorRepository.getMirrorLock(mirrorId);
        if (!lock.tryLock()) {
            throw new BusinessException(409, "Git mirror [" + mirrorId + "] is currently busy");
        }

        GitSyncRecord record = new GitSyncRecord();
        record.setSyncId("s" + LocalDateTime.now().format(SYNC_ID_FMT));
        record.setMirrorId(mirrorId);
        record.setAction("IMPORT");
        record.setSourceFileName(displayFileName);
        record.setStatus(GitSyncStatus.RUNNING);
        record.setStartTime(LocalDateTime.now());
        record.setLogFilePath(mirrorRepository.getSyncLogFile(mirrorId).toString());

        Path extractDir = null;
        try {
            GitMirrorConfig config = mirrorRepository.getMirrorOrThrow(mirrorId);
            Path repoDir = mirrorRepository.getBareRepoDir(mirrorId);
            gitClient.ensureBareRepo(repoDir);

            extractDir = Files.createTempDirectory(mirrorRepository.getTempDir(mirrorId), "extract-");
            ZipUtils.extractZipSafely(zipPath, extractDir);

            Path manifestFile = extractDir.resolve("manifest.json");
            if (!Files.exists(manifestFile)) {
                throw new BusinessException(400, "manifest.json missing in sync packet: " + displayFileName);
            }
            GitSyncManifest manifest = objectMapper.readValue(manifestFile.toFile(), GitSyncManifest.class);

            if (StringUtils.hasText(manifest.getMirrorId()) && !mirrorId.equals(manifest.getMirrorId())) {
                throw new BusinessException(400, "Packet mirrorId [" + manifest.getMirrorId()
                        + "] does not match target mirror [" + mirrorId + "]");
            }

            long seq = manifest.getSeq();
            long lastSeq = config.getLastAppliedSeq();
            record.setSeq(seq);
            record.setFull(manifest.isFull());
            record.setHasBundle(manifest.isHasBundle());

            if (seq <= lastSeq) {
                throw new BusinessException(409, "Duplicate or stale sync packet seq=" + seq + " (lastAppliedSeq=" + lastSeq + ")");
            }
            if (!manifest.isFull() && seq != lastSeq + 1) {
                throw new BusinessException(409, "Out-of-order incremental packet: expected seq="
                        + (lastSeq + 1) + ", got seq=" + seq + ". Supply missing packets or export a --full baseline.");
            }

            mirrorRepository.appendLog(mirrorId, String.format(
                    "Importing packet [%s]: seq=%d, isFull=%s, hasBundle=%s",
                    displayFileName, seq, manifest.isFull(), manifest.isHasBundle()));

            if (manifest.isHasBundle()) {
                String bundleName = StringUtils.hasText(manifest.getBundleFileName())
                        ? manifest.getBundleFileName()
                        : "changes.bundle";
                Path bundlePath = extractDir.resolve(bundleName).normalize();
                if (!bundlePath.startsWith(extractDir) || !Files.isRegularFile(bundlePath)) {
                    throw new BusinessException(400, "Bundle file missing in sync packet: " + bundleName);
                }
                gitClient.unbundleAndVerify(repoDir, bundlePath);
            }

            Map<String, String> upstreamRefs = manifest.getRefs();
            if (!upstreamRefs.isEmpty()) {
                Set<String> uniqueOids = new LinkedHashSet<>(upstreamRefs.values());
                gitClient.verifyObjectsExist(repoDir, uniqueOids);
            }

            // Update refs/upstream/* atomically
            Map<String, String> existingUpstream = listRefs(repoDir, List.of("refs/upstream/"));
            Map<String, String> desiredUpstream = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : upstreamRefs.entrySet()) {
                String ref = entry.getKey();
                if (ref.startsWith("refs/heads/") || ref.startsWith("refs/tags/")) {
                    desiredUpstream.put("refs/upstream/" + ref.substring("refs/".length()), entry.getValue());
                }
            }
            List<String> upstreamDeletes = existingUpstream.keySet().stream()
                    .filter(k -> !desiredUpstream.containsKey(k))
                    .toList();
            updateRefsBatch(repoDir, desiredUpstream, upstreamDeletes);

            RewritePushSummary summary = rewriteAndPush(config, true);

            record.setRewrittenCommits(summary.rewrittenCommits());
            record.setRewrittenTags(summary.rewrittenTags());
            record.setTargetBranches(summary.targetBranches());
            record.setTargetTags(summary.targetTags());
            record.setPushedRefs(summary.pushedRefs());
            record.setDeletedRemoteRefs(summary.deletedRemoteRefs());
            record.setStatus(GitSyncStatus.SUCCESS);
            record.setEndTime(LocalDateTime.now());
            record.setDurationMillis(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            mirrorRepository.saveSyncRecord(record);

            config.setLastAppliedSeq(seq);
            config.setLastSyncStatus(GitSyncStatus.SUCCESS);
            config.setLastSyncTime(record.getEndTime());
            config.setLastSyncError(null);
            config.setUpdatedAt(LocalDateTime.now());
            mirrorRepository.saveMirror(config);

            mirrorRepository.appendLog(mirrorId, String.format(
                    "Import seq=%d succeeded: commits=%d, tags=%d, pushedRefs=%d, deletedRemoteRefs=%d, elapsed=%dms",
                    seq, summary.rewrittenCommits(), summary.rewrittenTags(), summary.pushedRefs(),
                    summary.deletedRemoteRefs(), record.getDurationMillis()));
            return record;
        } catch (Exception e) {
            record.setStatus(GitSyncStatus.FAILED);
            record.setErrorMessage(e.getMessage());
            record.setEndTime(LocalDateTime.now());
            record.setDurationMillis(Duration.between(record.getStartTime(), record.getEndTime()).toMillis());
            mirrorRepository.saveSyncRecord(record);

            GitMirrorConfig config = mirrorRepository.getMirrorOrThrow(mirrorId);
            config.setLastSyncStatus(GitSyncStatus.FAILED);
            config.setLastSyncError(e.getMessage());
            config.setUpdatedAt(LocalDateTime.now());
            mirrorRepository.saveMirror(config);

            mirrorRepository.appendLog(mirrorId, "Import FAILED [" + displayFileName + "]: " + e.getMessage());
            throw (e instanceof BusinessException be)
                    ? be
                    : new BusinessException(500, "Failed importing sync packet: " + e.getMessage(), e);
        } finally {
            if (extractDir != null) {
                try {
                    ZipUtils.cleanDirectory(extractDir);
                } catch (IOException ignored) {
                }
            }
            lock.unlock();
        }
    }

    private record RewritePushSummary(
            int rewrittenCommits,
            int rewrittenTags,
            int targetBranches,
            int targetTags,
            int pushedRefs,
            int deletedRemoteRefs
    ) {
    }

    private RewritePushSummary rewriteAndPush(GitMirrorConfig config, boolean incremental) {
        String mirrorId = config.getMirrorId();
        Path repoDir = mirrorRepository.getBareRepoDir(mirrorId);

        Map<String, String> upstreamHeads = listRefs(repoDir, List.of("refs/upstream/heads/"));
        Map<String, String> upstreamTags = config.isSyncTags()
                ? listRefs(repoDir, List.of("refs/upstream/tags/"))
                : Map.of();

        Map<String, String> allUpstream = new LinkedHashMap<>(upstreamHeads);
        allUpstream.putAll(upstreamTags);

        Map<String, String> shaMap = incremental
                ? mirrorRepository.loadShaMap(mirrorId)
                : new LinkedHashMap<>();

        if (!incremental) {
            Map<String, String> mappedRefs = listRefs(repoDir, List.of("refs/sync-mapped/"));
            updateRefsBatch(repoDir, Map.of(), mappedRefs.keySet());
        }

        int rewrittenCommits = 0;
        int rewrittenTags = 0;
        List<Map.Entry<String, String>> newEntries = List.of();

        if (!allUpstream.isEmpty()) {
            List<String> sortedRefs = new ArrayList<>(allUpstream.keySet());
            sortedRefs.sort(String::compareTo);
            String uninterestingPrefix = null;
            if (incremental) {
                Map<String, String> mappedRefs = listRefs(repoDir, List.of("refs/sync-mapped/"));
                if (!mappedRefs.isEmpty()) {
                    uninterestingPrefix = "refs/sync-mapped/";
                }
            }

            List<String> rawCommits = gitClient.revListTopoReverse(repoDir, sortedRefs, uninterestingPrefix);
            List<String> candidateCommits = new ArrayList<>();
            for (String oid : rawCommits) {
                if (!shaMap.containsKey(oid)) {
                    candidateCommits.add(oid);
                }
            }

            GitEmailRewriteEngine.RewriteResult res = rewriteEngine.rewriteCommitsAndTags(
                    repoDir,
                    candidateCommits,
                    upstreamTags,
                    shaMap,
                    config.getEmailRewriteRule()
            );
            rewrittenCommits = res.rewrittenCommits();
            rewrittenTags = res.rewrittenTags();
            newEntries = res.newEntries();
        }

        if (incremental) {
            mirrorRepository.appendShaMap(mirrorId, newEntries);
        } else {
            mirrorRepository.writeFullShaMap(mirrorId, shaMap);
        }

        // Build desired refs/rewritten/*
        Map<String, String> desiredRewritten = new LinkedHashMap<>();
        int branchCount = 0;
        for (Map.Entry<String, String> entry : upstreamHeads.entrySet()) {
            String branch = entry.getKey().substring("refs/upstream/heads/".length());
            if (!matchesBranchFilters(branch, config.getBranchIncludePrefixes(), config.getBranchExcludePrefixes())) {
                continue;
            }
            String mappedOid = shaMap.get(entry.getValue());
            if (mappedOid == null) {
                throw new BusinessException(500, "Missing rewritten SHA for branch " + branch + " (" + entry.getValue() + ")");
            }
            desiredRewritten.put("refs/rewritten/heads/" + branch, mappedOid);
            branchCount++;
        }

        int tagCount = 0;
        for (Map.Entry<String, String> entry : upstreamTags.entrySet()) {
            String tag = entry.getKey().substring("refs/upstream/tags/".length());
            String mappedOid = shaMap.get(entry.getValue());
            if (mappedOid == null) {
                throw new BusinessException(500, "Missing rewritten SHA for tag " + tag + " (" + entry.getValue() + ")");
            }
            desiredRewritten.put("refs/rewritten/tags/" + tag, mappedOid);
            tagCount++;
        }

        Map<String, String> existingRewritten = listRefs(repoDir, List.of("refs/rewritten/"));
        List<String> rewrittenDeletes = existingRewritten.keySet().stream()
                .filter(k -> !desiredRewritten.containsKey(k))
                .toList();
        updateRefsBatch(repoDir, desiredRewritten, rewrittenDeletes);

        // Advance refs/sync-mapped/*
        Map<String, String> desiredMapped = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : allUpstream.entrySet()) {
            desiredMapped.put("refs/sync-mapped/" + entry.getKey().substring("refs/upstream/".length()), entry.getValue());
        }
        Map<String, String> existingMapped = listRefs(repoDir, List.of("refs/sync-mapped/"));
        List<String> mappedDeletes = existingMapped.keySet().stream()
                .filter(k -> !desiredMapped.containsKey(k))
                .toList();
        updateRefsBatch(repoDir, desiredMapped, mappedDeletes);

        int[] pushCounts = pushToPrivateRepo(repoDir, config, desiredRewritten, !incremental);
        return new RewritePushSummary(rewrittenCommits, rewrittenTags, branchCount, tagCount, pushCounts[0], pushCounts[1]);
    }

    private int[] pushToPrivateRepo(
            Path repoDir,
            GitMirrorConfig config,
            Map<String, String> desiredRewritten,
            boolean forceOverride
    ) {
        boolean force = config.isForcePush() || forceOverride;
        boolean hasBranchFilter = !isEmpty(config.getBranchIncludePrefixes()) || !isEmpty(config.getBranchExcludePrefixes());

        Map<String, String> remoteHeads = new LinkedHashMap<>();
        Map<String, String> remoteTags = new LinkedHashMap<>();
        if (config.isPruneTargetRefs()) {
            Map<String, String> remoteRefs = gitClient.listRemoteRefs(
                    repoDir, config.getTargetRepoUrl(), config.getTargetAuth());
            for (Map.Entry<String, String> entry : remoteRefs.entrySet()) {
                String refName = entry.getKey();
                if (refName.startsWith("refs/heads/")) {
                    remoteHeads.put(refName, entry.getValue());
                } else if (refName.startsWith("refs/tags/")) {
                    remoteTags.put(refName, entry.getValue());
                }
            }
        }

        List<JGitRepositoryClient.RemotePushSpec> pushSpecs = new ArrayList<>();
        int pushedCount = 0;
        int deletedCount = 0;

        List<String> sortedKeys = new ArrayList<>(desiredRewritten.keySet());
        sortedKeys.sort(String::compareTo);
        for (String k : sortedKeys) {
            if (k.startsWith("refs/rewritten/heads/")) {
                String branch = k.substring("refs/rewritten/heads/".length());
                pushSpecs.add(new JGitRepositoryClient.RemotePushSpec(k, "refs/heads/" + branch, force));
                pushedCount++;
            } else if (k.startsWith("refs/rewritten/tags/") && config.isSyncTags()) {
                String tag = k.substring("refs/rewritten/tags/".length());
                pushSpecs.add(new JGitRepositoryClient.RemotePushSpec(k, "refs/tags/" + tag, force));
                pushedCount++;
            }
        }

        if (config.isPruneTargetRefs()) {
            for (String rh : remoteHeads.keySet()) {
                String branch = rh.substring("refs/heads/".length());
                boolean managed = !hasBranchFilter || matchesBranchFilters(
                        branch, config.getBranchIncludePrefixes(), config.getBranchExcludePrefixes());
                if (managed && !desiredRewritten.containsKey("refs/rewritten/heads/" + branch)) {
                    pushSpecs.add(new JGitRepositoryClient.RemotePushSpec(null, rh, true));
                    deletedCount++;
                }
            }
            if (config.isSyncTags()) {
                for (String rt : remoteTags.keySet()) {
                    String tag = rt.substring("refs/tags/".length());
                    if (!desiredRewritten.containsKey("refs/rewritten/tags/" + tag)) {
                        pushSpecs.add(new JGitRepositoryClient.RemotePushSpec(null, rt, true));
                        deletedCount++;
                    }
                }
            }
        }

        if (!pushSpecs.isEmpty()) {
            gitClient.pushRefs(repoDir, config.getTargetRepoUrl(), config.getTargetAuth(), pushSpecs);
        }

        return new int[]{pushedCount, deletedCount};
    }

    private Map<String, String> listRefs(Path repoDir, List<String> prefixes) {
        return gitClient.listRefs(repoDir, prefixes);
    }

    private void updateRefsBatch(Path repoDir, Map<String, String> updates, Collection<String> deletes) {
        gitClient.updateRefsBatch(repoDir, updates, deletes);
    }

    private void validateAuth(GitAuthConfig auth) {
        if (auth == null || auth.getAuthType() == null || auth.getAuthType() == GitAuthType.NONE) {
            return;
        }
        if (auth.getAuthType() == GitAuthType.SSH_KEY && !StringUtils.hasText(auth.getSshPrivateKeyPath())) {
            throw new BusinessException(400, "sshPrivateKeyPath is required when targetAuth.authType=SSH_KEY");
        }
        if (auth.getAuthType() == GitAuthType.HTTPS_TOKEN && !StringUtils.hasText(auth.getHttpsToken())) {
            throw new BusinessException(400, "httpsToken is required when targetAuth.authType=HTTPS_TOKEN");
        }
    }

    private void archiveFailedTempZip(String mirrorId, Path tempZip, String origName) {
        if (tempZip == null || !Files.exists(tempZip)) {
            return;
        }
        try {
            Files.createDirectories(mirrorRepository.getFailedDir(mirrorId));
            Path dest = mirrorRepository.getFailedDir(mirrorId).resolve(sanitizeFilename(origName));
            Files.move(tempZip, dest, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    private static String sanitizeFilename(String name) {
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static boolean matchesBranchFilters(String branch, List<String> includes, List<String> excludes) {
        if (!isEmpty(includes)) {
            boolean matched = false;
            for (String p : includes) {
                if (StringUtils.hasText(p) && branch.startsWith(p)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return false;
            }
        }
        if (!isEmpty(excludes)) {
            for (String p : excludes) {
                if (StringUtils.hasText(p) && branch.startsWith(p)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isEmpty(List<String> list) {
        return list == null || list.isEmpty();
    }

    private static long extractSeqSortKey(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String[] parts = stem.split("-");
        for (int i = parts.length - 1; i >= 0; i--) {
            String part = parts[i];
            if (!part.isEmpty() && part.chars().allMatch(Character::isDigit)) {
                try {
                    return Long.parseLong(part);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return Long.MAX_VALUE;
    }
}
