package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.EmailIdentity;
import com.example.quickdeploy.model.EmailRewriteRule;
import com.example.quickdeploy.model.FallbackEmailMode;
import com.example.quickdeploy.model.GitAuthConfig;
import com.example.quickdeploy.model.GitAuthType;
import com.example.quickdeploy.model.GitMirrorConfig;
import com.example.quickdeploy.model.GitSyncManifest;
import com.example.quickdeploy.model.GitSyncRecord;
import com.example.quickdeploy.model.GitSyncStatus;
import com.example.quickdeploy.model.dto.GitMirrorRequest;
import com.example.quickdeploy.repository.GitMirrorRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.BundleWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 纯 Java JGit 同步镜像全流程测试（不依赖宿主机 git 命令）。
 */
class GitMirrorServiceJGitTest {

    @TempDir
    Path tempDir;

    @Test
    void testFullIncrementalRebuildAndBranchFilterWithPureJavaJGit() throws Exception {
        Path workspaceRoot = tempDir.resolve("workspaces");
        Path sourceRepoDir = tempDir.resolve("source-work");
        Path targetBareDir = tempDir.resolve("target-bare.git");

        try (Repository targetBare = new FileRepositoryBuilder()
                .setGitDir(targetBareDir.toFile())
                .setBare()
                .build()) {
            targetBare.create(true);
        }

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        DeployProperties props = new DeployProperties();
        props.setWorkspaceRoot(workspaceRoot.toString());

        JGitRepositoryClient gitClient = new JGitRepositoryClient(props);
        GitMirrorRepository mirrorRepo = new GitMirrorRepository(props, mapper);
        GitEmailRewriteEngine rewriteEngine = new GitEmailRewriteEngine(gitClient);
        GitMirrorService service = new GitMirrorService(mirrorRepo, gitClient, rewriteEngine, mapper);

        GitMirrorRequest req = new GitMirrorRequest();
        req.setMirrorId("demo-mirror");
        req.setName("Demo Pure JGit Mirror");
        req.setTargetRepoUrl(targetBareDir.toAbsolutePath().toString());
        GitAuthConfig auth = new GitAuthConfig();
        auth.setAuthType(GitAuthType.NONE);
        req.setTargetAuth(auth);
        req.setSyncTags(true);
        req.setPruneTargetRefs(true);
        req.setForcePush(true);
        req.setBranchIncludePrefixes(List.of("backend-refactor"));

        EmailRewriteRule rule = new EmailRewriteRule();
        rule.getExactEmailMap().put("jiaqiang.end@gmail.com",
                new EmailIdentity("jiaqiang@ft.cntaiping.com", ""));
        rule.setFallbackMode(FallbackEmailMode.KEEP);
        rule.setRewriteAuthor(true);
        rule.setRewriteCommitter(true);
        rule.setRewriteTagger(true);
        rule.setRewriteTrailers(true);
        req.setEmailRewriteRule(rule);

        GitMirrorConfig saved = service.saveOrUpdateMirror(req);
        assertEquals("demo-mirror", saved.getMirrorId());

        PersonIdent origIdent = new PersonIdent(
                "Jiaqiang",
                "jiaqiang.end@gmail.com",
                Instant.ofEpochSecond(1790000000L),
                ZoneOffset.ofHours(8));

        RevCommit c1;
        RevCommit cMain;
        try (Git srcGit = Git.init().setDirectory(sourceRepoDir.toFile()).setInitialBranch("backend-refactor").call()) {
            Files.writeString(sourceRepoDir.resolve("README.md"), "hello v1\n", StandardCharsets.UTF_8);
            srcGit.add().addFilepattern("README.md").call();
            c1 = srcGit.commit()
                    .setAuthor(origIdent)
                    .setCommitter(origIdent)
                    .setMessage("init commit\n\nSigned-off-by: Jiaqiang <jiaqiang.end@gmail.com>\n")
                    .call();

            srcGit.tag()
                    .setName("v1.0.0")
                    .setTagger(origIdent)
                    .setMessage("Release v1.0.0")
                    .setAnnotated(true)
                    .setObjectId(c1)
                    .call();

            srcGit.checkout().setCreateBranch(true).setName("main").call();
            Files.writeString(sourceRepoDir.resolve("MAIN.txt"), "main only\n", StandardCharsets.UTF_8);
            srcGit.add().addFilepattern("MAIN.txt").call();
            cMain = srcGit.commit()
                    .setAuthor(origIdent)
                    .setCommitter(origIdent)
                    .setMessage("main branch commit")
                    .call();

            byte[] fullZipBytes = buildSyncPacketZip(
                    srcGit.getRepository(),
                    mapper,
                    "demo-mirror",
                    1L,
                    true,
                    null,
                    Map.of(
                            "refs/heads/backend-refactor", c1,
                            "refs/heads/main", cMain,
                            "refs/tags/v1.0.0", srcGit.getRepository().exactRef("refs/tags/v1.0.0").getObjectId()
                    )
            );
            MockMultipartFile fullFile = new MockMultipartFile(
                    "file", "sync-000001-full.zip", "application/zip", fullZipBytes);

            GitSyncRecord rec1 = service.importUploadedPacket("demo-mirror", fullFile);
            assertEquals(GitSyncStatus.SUCCESS, rec1.getStatus());
            assertEquals(2, rec1.getRewrittenCommits());
            assertEquals(1, rec1.getRewrittenTags());
            assertEquals(1, rec1.getTargetBranches());
            assertEquals(1, rec1.getTargetTags());

            try (Repository targetRepo = gitClient.openBareRepository(targetBareDir);
                 RevWalk walk = new RevWalk(targetRepo)) {
                Ref targetBranch = targetRepo.exactRef("refs/heads/backend-refactor");
                assertNotNull(targetBranch);
                assertNull(targetRepo.exactRef("refs/heads/main"));

                RevCommit pushedCommit = walk.parseCommit(targetBranch.getObjectId());
                assertEquals("jiaqiang@ft.cntaiping.com", pushedCommit.getAuthorIdent().getEmailAddress());
                assertEquals("Jiaqiang", pushedCommit.getAuthorIdent().getName());
                assertEquals("jiaqiang@ft.cntaiping.com", pushedCommit.getCommitterIdent().getEmailAddress());
                assertTrue(pushedCommit.getFullMessage().contains("Signed-off-by: Jiaqiang <jiaqiang@ft.cntaiping.com>"));

                Ref targetTagRef = targetRepo.exactRef("refs/tags/v1.0.0");
                assertNotNull(targetTagRef);
                RevTag pushedTag = walk.parseTag(targetTagRef.getObjectId());
                assertEquals("jiaqiang@ft.cntaiping.com", pushedTag.getTaggerIdent().getEmailAddress());
                assertEquals(pushedCommit.getId(), pushedTag.getObject().getId());
            }

            // 增量提交（seq=2）
            srcGit.checkout().setName("backend-refactor").call();
            Files.writeString(sourceRepoDir.resolve("README.md"), "hello v2\n", StandardCharsets.UTF_8);
            srcGit.add().addFilepattern("README.md").call();
            RevCommit c2 = srcGit.commit()
                    .setAuthor(origIdent)
                    .setCommitter(origIdent)
                    .setMessage("second commit")
                    .call();

            byte[] incZipBytes = buildSyncPacketZip(
                    srcGit.getRepository(),
                    mapper,
                    "demo-mirror",
                    2L,
                    false,
                    c1,
                    Map.of(
                            "refs/heads/backend-refactor", c2,
                            "refs/heads/main", cMain,
                            "refs/tags/v1.0.0", srcGit.getRepository().exactRef("refs/tags/v1.0.0").getObjectId()
                    )
            );
            MockMultipartFile incFile = new MockMultipartFile(
                    "file", "sync-000002-inc.zip", "application/zip", incZipBytes);

            GitSyncRecord rec2 = service.importUploadedPacket("demo-mirror", incFile);
            assertEquals(GitSyncStatus.SUCCESS, rec2.getStatus());
            assertEquals(1, rec2.getRewrittenCommits());

            try (Repository targetRepo = gitClient.openBareRepository(targetBareDir);
                 RevWalk walk = new RevWalk(targetRepo)) {
                Ref targetBranch = targetRepo.exactRef("refs/heads/backend-refactor");
                assertNotNull(targetBranch);
                RevCommit tip = walk.parseCommit(targetBranch.getObjectId());
                assertEquals("second commit", tip.getShortMessage());
                assertEquals("jiaqiang@ft.cntaiping.com", tip.getAuthorIdent().getEmailAddress());
                assertEquals(1, tip.getParentCount());
                RevCommit parent = walk.parseCommit(tip.getParent(0).getId());
                assertEquals("jiaqiang@ft.cntaiping.com", parent.getAuthorIdent().getEmailAddress());
            }

            // 修改邮箱规则并重放 rebuild
            req.getEmailRewriteRule().getExactEmailMap().put(
                    "jiaqiang.end@gmail.com",
                    new EmailIdentity("new.name@ft.cntaiping.com", "QiangJia")
            );
            service.saveOrUpdateMirror(req);
            GitSyncRecord rebuildRec = service.rebuildMirror("demo-mirror");
            assertEquals(GitSyncStatus.SUCCESS, rebuildRec.getStatus());
            assertEquals(3, rebuildRec.getRewrittenCommits());

            try (Repository targetRepo = gitClient.openBareRepository(targetBareDir);
                 RevWalk walk = new RevWalk(targetRepo)) {
                Ref targetBranch = targetRepo.exactRef("refs/heads/backend-refactor");
                RevCommit tip = walk.parseCommit(targetBranch.getObjectId());
                assertEquals("new.name@ft.cntaiping.com", tip.getAuthorIdent().getEmailAddress());
                assertEquals("QiangJia", tip.getAuthorIdent().getName());
            }

            // 验证缺失前置提交的乱序/断档增量包会抛出 BusinessException
            Files.writeString(sourceRepoDir.resolve("README.md"), "hello v3\n", StandardCharsets.UTF_8);
            srcGit.add().addFilepattern("README.md").call();
            RevCommit c3 = srcGit.commit().setAuthor(origIdent).setCommitter(origIdent).setMessage("third").call();
            Files.writeString(sourceRepoDir.resolve("README.md"), "hello v4\n", StandardCharsets.UTF_8);
            srcGit.add().addFilepattern("README.md").call();
            RevCommit c4 = srcGit.commit().setAuthor(origIdent).setCommitter(origIdent).setMessage("fourth").call();
            byte[] missingBaseBundle = buildSyncPacketZip(
                    srcGit.getRepository(),
                    mapper,
                    "demo-mirror",
                    3L,
                    false,
                    c3,
                    Map.of("refs/heads/backend-refactor", c4)
            );
            MockMultipartFile badFile = new MockMultipartFile(
                    "file", "sync-000003-inc.zip", "application/zip", missingBaseBundle);
            assertThrows(BusinessException.class, () -> service.importUploadedPacket("demo-mirror", badFile));
        }
    }

    private static byte[] buildSyncPacketZip(
            Repository repo,
            ObjectMapper mapper,
            String mirrorId,
            long seq,
            boolean isFull,
            RevCommit assumeCommit,
            Map<String, ObjectId> includedRefs
    ) throws IOException {
        BundleWriter writer = new BundleWriter(repo);
        Map<String, String> refMap = new LinkedHashMap<>();
        for (Map.Entry<String, ObjectId> entry : includedRefs.entrySet()) {
            writer.include(entry.getKey(), entry.getValue());
            refMap.put(entry.getKey(), entry.getValue().name());
        }
        if (assumeCommit != null) {
            writer.assume(assumeCommit);
        }

        ByteArrayOutputStream bundleOut = new ByteArrayOutputStream();
        try (OutputStream out = bundleOut) {
            writer.writeBundle(NullProgressMonitor.INSTANCE, out);
        }

        GitSyncManifest manifest = new GitSyncManifest();
        manifest.setProtocolVersion(1);
        manifest.setMirrorId(mirrorId);
        manifest.setSeq(seq);
        manifest.setFull(isFull);
        manifest.setHasBundle(true);
        manifest.setBundleFileName("changes.bundle");
        manifest.setRefs(refMap);

        ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipOut)) {
            zos.putNextEntry(new ZipEntry("manifest.json"));
            zos.write(mapper.writeValueAsBytes(manifest));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("changes.bundle"));
            zos.write(bundleOut.toByteArray());
            zos.closeEntry();
        }
        return zipOut.toByteArray();
    }
}
