package com.example.quickdeploy.service;

import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.EmailIdentity;
import com.example.quickdeploy.model.EmailRewriteRule;
import com.example.quickdeploy.model.FallbackEmailMode;
import com.example.quickdeploy.model.GitSyncManifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitEmailRewriteEngineTest {

    private final GitEmailRewriteEngine engine = new GitEmailRewriteEngine(new JGitRepositoryClient(new DeployProperties()));

    @Test
    void testEmailResolutionPriority() {
        EmailRewriteRule rule = new EmailRewriteRule();
        rule.getExactEmailMap().put("Alice@Gmail.com", new EmailIdentity("alice.zhang@corp.internal", "Alice Zhang"));
        rule.getDomainMap().put("@vendor.io", "corp.internal");
        rule.setFallbackMode(FallbackEmailMode.REPLACE_DOMAIN);
        rule.setFallbackDomain("sync.corp.internal");

        var exact = engine.resolveIdentity("Alice", "alice@gmail.com", rule);
        assertEquals("Alice Zhang", exact.name());
        assertEquals("alice.zhang@corp.internal", exact.email());

        var domain = engine.resolveIdentity("Bob", "bob@Vendor.IO", rule);
        assertEquals("Bob", domain.name());
        assertEquals("bob@corp.internal", domain.email());

        var fallback = engine.resolveIdentity("Carol", "carol@opensource.org", rule);
        assertEquals("Carol", fallback.name());
        assertEquals("carol@sync.corp.internal", fallback.email());
    }

    @Test
    void testCommitParsingAndGpgSigStrippingAndTrailerRewrite() {
        EmailRewriteRule rule = new EmailRewriteRule();
        rule.getExactEmailMap().put("alice@gmail.com", new EmailIdentity("alice.zhang@corp.internal", "Alice Zhang"));
        rule.setRewriteTrailers(true);

        String rawCommit = ""
                + "tree 4b825dc642cb6eb9a060e54bf8d69288fbee4904\n"
                + "parent 1111111111111111111111111111111111111111\n"
                + "author Alice <alice@gmail.com> 1790000000 +0800\n"
                + "committer Alice <alice@gmail.com> 1790000000 +0800\n"
                + "gpgsig -----BEGIN PGP SIGNATURE-----\n"
                + " iQEzFAKE\n"
                + " -----END PGP SIGNATURE-----\n"
                + "\n"
                + "初始提交\n\nSigned-off-by: Alice <alice@gmail.com>\n";

        var parsed = engine.parseCommitRaw(rawCommit.getBytes(StandardCharsets.UTF_8));
        assertTrue(parsed.strippedSignatureOrMergetag());
        assertEquals(1, parsed.parents().size());

        var authorRewritten = engine.rewriteIdentLine(parsed.authorLine(), "author", rule, true);
        assertTrue(authorRewritten.changed());
        assertEquals("author Alice Zhang <alice.zhang@corp.internal> 1790000000 +0800", authorRewritten.line());

        var msgRewritten = engine.rewriteMessageTrailers(parsed.messageBytes(), rule);
        assertTrue(msgRewritten.changed());
        String msgStr = new String(msgRewritten.bytes(), StandardCharsets.UTF_8);
        assertTrue(msgStr.contains("初始提交"));
        assertTrue(msgStr.contains("Signed-off-by: Alice Zhang <alice.zhang@corp.internal>"));
    }

    @Test
    void testAnnotatedTagRewriteAndManifestJsonProperty() throws Exception {
        EmailRewriteRule rule = new EmailRewriteRule();
        rule.getDomainMap().put("ext.com", "corp.internal");

        String rawTag = ""
                + "object 1111111111111111111111111111111111111111\n"
                + "type commit\n"
                + "tag v1.0\n"
                + "tagger Bob <bob@ext.com> 1790001000 +0800\n"
                + "\n"
                + "Release 1.0\n"
                + "\n-----BEGIN PGP SIGNATURE-----\nFAKE\n-----END PGP SIGNATURE-----\n";

        var result = engine.rewriteAnnotatedTagRaw(
                rawTag.getBytes(StandardCharsets.UTF_8),
                Map.of("1111111111111111111111111111111111111111", "2222222222222222222222222222222222222222"),
                rule
        );
        assertTrue(result.changed());
        String rewritten = new String(result.bytes(), StandardCharsets.UTF_8);
        assertTrue(rewritten.contains("object 2222222222222222222222222222222222222222"));
        assertTrue(rewritten.contains("tagger Bob <bob@corp.internal> 1790001000 +0800"));
        assertFalse(rewritten.contains("BEGIN PGP SIGNATURE"));

        ObjectMapper mapper = new ObjectMapper();
        GitSyncManifest manifest = mapper.readValue(
                "{\"protocolVersion\":1,\"mirrorId\":\"demo\",\"seq\":1,\"isFull\":true,\"hasBundle\":true}",
                GitSyncManifest.class
        );
        assertTrue(manifest.isFull());
        assertTrue(manifest.isHasBundle());
        assertEquals(1L, manifest.getSeq());
    }
}
