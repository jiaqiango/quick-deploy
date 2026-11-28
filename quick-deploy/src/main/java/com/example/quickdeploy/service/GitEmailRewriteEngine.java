package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.model.EmailIdentity;
import com.example.quickdeploy.model.EmailRewriteRule;
import com.example.quickdeploy.model.FallbackEmailMode;
import org.eclipse.jgit.errors.MissingObjectException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class GitEmailRewriteEngine {

    private static final Pattern IDENT_LINE_PATTERN =
            Pattern.compile("^(author|committer|tagger) (.*) <([^<>]*)> (-?\\d+ [+-]\\d{4})$");

    private static final Pattern TRAILER_LINE_PATTERN =
            Pattern.compile("^((?:Signed-off-by|Co-authored-by|Acked-by|Reviewed-by|Tested-by):\\s*)(.*?)\\s*<([^<>]+)>\\s*$",
                    Pattern.CASE_INSENSITIVE);

    private static final Pattern PGP_TAG_SIG_PATTERN =
            Pattern.compile("\\r?\\n-----BEGIN PGP SIGNATURE-----.*?-----END PGP SIGNATURE-----\\r?\\n?",
                    Pattern.DOTALL);

    private final JGitRepositoryClient gitClient;

    public GitEmailRewriteEngine(JGitRepositoryClient gitClient) {
        this.gitClient = gitClient;
    }

    public record IdentityPair(String name, String email) {
    }

    public record RewriteResult(int rewrittenCommits, int rewrittenTags, List<Map.Entry<String, String>> newEntries) {
    }

    public record GitRawObject(String type, byte[] data) {
    }

    public record ParsedCommit(
            String treeOid,
            List<String> parents,
            String authorLine,
            String committerLine,
            String encoding,
            boolean strippedSignatureOrMergetag,
            List<byte[]> extraHeaders,
            byte[] messageBytes
    ) {
    }

    public IdentityPair resolveIdentity(String origName, String origEmail, EmailRewriteRule rule) {
        String safeName = origName != null ? origName : "";
        String safeEmail = origEmail != null ? origEmail : "";
        if (rule == null) {
            return new IdentityPair(safeName, safeEmail);
        }

        String normalized = safeEmail.trim().toLowerCase(Locale.ROOT);

        // 1. Exact email map (case-insensitive)
        if (rule.getExactEmailMap() != null) {
            for (Map.Entry<String, EmailIdentity> entry : rule.getExactEmailMap().entrySet()) {
                if (entry.getKey() != null && entry.getKey().trim().toLowerCase(Locale.ROOT).equals(normalized)) {
                    EmailIdentity mapped = entry.getValue();
                    if (mapped != null) {
                        String newEmail = StringUtils.hasText(mapped.getEmail()) ? mapped.getEmail().trim() : safeEmail;
                        String newName = StringUtils.hasText(mapped.getName()) ? mapped.getName().trim() : safeName;
                        return new IdentityPair(newName, newEmail);
                    }
                }
            }
        }

        // 2. Domain map
        int atIdx = safeEmail.lastIndexOf('@');
        if (atIdx >= 0 && rule.getDomainMap() != null) {
            String localPart = safeEmail.substring(0, atIdx);
            String domain = safeEmail.substring(atIdx + 1).trim().toLowerCase(Locale.ROOT);
            for (Map.Entry<String, String> entry : rule.getDomainMap().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    String oldDom = stripLeadingAt(entry.getKey().trim()).toLowerCase(Locale.ROOT);
                    String newDom = stripLeadingAt(entry.getValue().trim());
                    if (oldDom.equals(domain) && !newDom.isEmpty()) {
                        return new IdentityPair(safeName, localPart + "@" + newDom);
                    }
                }
            }
        }

        // 3. Fallback policy
        FallbackEmailMode mode = rule.getFallbackMode() != null ? rule.getFallbackMode() : FallbackEmailMode.KEEP;
        if (mode == FallbackEmailMode.REPLACE_DOMAIN) {
            if (atIdx >= 0 && StringUtils.hasText(rule.getFallbackDomain())) {
                String localPart = safeEmail.substring(0, atIdx);
                String fallbackDom = stripLeadingAt(rule.getFallbackDomain().trim());
                if (!fallbackDom.isEmpty()) {
                    return new IdentityPair(safeName, localPart + "@" + fallbackDom);
                }
            }
            if (StringUtils.hasText(rule.getFallbackEmail())) {
                String newName = StringUtils.hasText(rule.getFallbackName()) ? rule.getFallbackName().trim() : safeName;
                return new IdentityPair(newName, rule.getFallbackEmail().trim());
            }
        } else if (mode == FallbackEmailMode.FIXED) {
            if (StringUtils.hasText(rule.getFallbackEmail())) {
                String newName = StringUtils.hasText(rule.getFallbackName()) ? rule.getFallbackName().trim() : safeName;
                return new IdentityPair(newName, rule.getFallbackEmail().trim());
            }
        }

        return new IdentityPair(safeName, safeEmail);
    }

    public record IdentRewriteResult(String line, boolean changed) {
    }

    public IdentRewriteResult rewriteIdentLine(String identLine, String expectedRole, EmailRewriteRule rule, boolean enabled) {
        if (!enabled || !StringUtils.hasText(identLine)) {
            return new IdentRewriteResult(identLine, false);
        }
        Matcher m = IDENT_LINE_PATTERN.matcher(identLine);
        if (!m.matches()) {
            return new IdentRewriteResult(identLine, false);
        }
        String role = m.group(1);
        String origName = m.group(2);
        String origEmail = m.group(3);
        String timestampTz = m.group(4);
        if (!expectedRole.equals(role)) {
            return new IdentRewriteResult(identLine, false);
        }
        IdentityPair resolved = resolveIdentity(origName, origEmail, rule);
        if (resolved.name().equals(origName) && resolved.email().equals(origEmail)) {
            return new IdentRewriteResult(identLine, false);
        }
        return new IdentRewriteResult(role + " " + resolved.name() + " <" + resolved.email() + "> " + timestampTz, true);
    }

    public record BytesRewriteResult(byte[] bytes, boolean changed) {
    }

    public BytesRewriteResult rewriteMessageTrailers(byte[] messageBytes, EmailRewriteRule rule) {
        if (rule == null || !rule.isRewriteTrailers() || messageBytes == null || messageBytes.length == 0) {
            return new BytesRewriteResult(messageBytes != null ? messageBytes : new byte[0], false);
        }

        // Preserve non-UTF-8 binary/legacy commits intact by decoding line-by-line strictly
        ByteArrayOutputStream out = new ByteArrayOutputStream(messageBytes.length);
        boolean changed = false;
        int start = 0;
        while (start < messageBytes.length) {
            int nl = indexOfByte(messageBytes, (byte) '\n', start);
            int lineEnd = nl == -1 ? messageBytes.length : nl + 1;
            int contentEnd = lineEnd;
            if (nl != -1) {
                contentEnd = (nl > start && messageBytes[nl - 1] == '\r') ? nl - 1 : nl;
            }
            byte[] lineContent = Arrays.copyOfRange(messageBytes, start, contentEnd);
            byte[] lineEnding = Arrays.copyOfRange(messageBytes, contentEnd, lineEnd);

            String decoded = tryDecodeUtf8(lineContent);
            if (decoded != null) {
                Matcher m = TRAILER_LINE_PATTERN.matcher(decoded);
                if (m.matches()) {
                    String prefix = m.group(1);
                    String name = m.group(2);
                    String email = m.group(3);
                    IdentityPair resolved = resolveIdentity(name, email, rule);
                    if (!resolved.name().equals(name) || !resolved.email().equals(email)) {
                        String namePart = resolved.name().isEmpty() ? "" : resolved.name() + " ";
                        String replaced = prefix + namePart + "<" + resolved.email() + ">";
                        out.writeBytes(replaced.getBytes(StandardCharsets.UTF_8));
                        out.writeBytes(lineEnding);
                        changed = true;
                        start = lineEnd;
                        continue;
                    }
                }
            }
            out.writeBytes(lineContent);
            out.writeBytes(lineEnding);
            start = lineEnd;
        }
        return changed ? new BytesRewriteResult(out.toByteArray(), true) : new BytesRewriteResult(messageBytes, false);
    }

    public ParsedCommit parseCommitRaw(byte[] rawCommit) {
        int sep = indexOfDoubleNewline(rawCommit);
        byte[] headerBytes = sep == -1 ? rawCommit : Arrays.copyOfRange(rawCommit, 0, sep);
        byte[] messageBytes = sep == -1 ? new byte[0] : Arrays.copyOfRange(rawCommit, sep + 2, rawCommit.length);

        List<byte[]> lines = splitLines(headerBytes);
        String treeOid = "";
        List<String> parents = new ArrayList<>();
        String authorLine = "";
        String committerLine = "";
        String encoding = "";
        boolean strippedSig = false;
        List<byte[]> extraHeaders = new ArrayList<>();

        int i = 0;
        while (i < lines.size()) {
            byte[] line = lines.get(i);
            List<byte[]> fullBlock = new ArrayList<>();
            fullBlock.add(line);
            int j = i + 1;
            while (j < lines.size() && lines.get(j).length > 0 && lines.get(j)[0] == ' ') {
                fullBlock.add(lines.get(j));
                j++;
            }
            i = j;

            String lineStr = new String(line, StandardCharsets.UTF_8);
            int sp = lineStr.indexOf(' ');
            String key = sp >= 0 ? lineStr.substring(0, sp) : lineStr;
            String val = sp >= 0 ? lineStr.substring(sp + 1) : "";

            switch (key) {
                case "tree" -> treeOid = val.trim();
                case "parent" -> parents.add(val.trim());
                case "author" -> authorLine = lineStr;
                case "committer" -> committerLine = lineStr;
                case "encoding" -> encoding = val.trim();
                case "gpgsig", "gpgsig-sha256", "mergetag" -> strippedSig = true;
                default -> extraHeaders.addAll(fullBlock);
            }
        }

        return new ParsedCommit(treeOid, parents, authorLine, committerLine, encoding, strippedSig, extraHeaders, messageBytes);
    }

    public BytesRewriteResult rewriteAnnotatedTagRaw(byte[] rawTag, Map<String, String> shaMap, EmailRewriteRule rule) {
        int sep = indexOfDoubleNewline(rawTag);
        byte[] headerBytes = sep == -1 ? rawTag : Arrays.copyOfRange(rawTag, 0, sep);
        byte[] bodyBytes = sep == -1 ? new byte[0] : Arrays.copyOfRange(rawTag, sep + 2, rawTag.length);

        String[] headerLines = new String(headerBytes, StandardCharsets.UTF_8).split("\n", -1);
        List<String> newHeaders = new ArrayList<>(headerLines.length);
        String targetOid = "";
        String targetType = "";
        boolean changed = false;

        for (String line : headerLines) {
            int sp = line.indexOf(' ');
            String key = sp >= 0 ? line.substring(0, sp) : line;
            String val = sp >= 0 ? line.substring(sp + 1) : "";
            if ("object".equals(key)) {
                targetOid = val.trim();
                newHeaders.add(line);
            } else if ("type".equals(key)) {
                targetType = val.trim();
                newHeaders.add(line);
            } else if ("tagger".equals(key)) {
                boolean enabled = rule == null || rule.isRewriteTagger();
                IdentRewriteResult res = rewriteIdentLine(line, "tagger", rule, enabled);
                newHeaders.add(res.line());
                if (res.changed()) {
                    changed = true;
                }
            } else {
                newHeaders.add(line);
            }
        }

        if (("commit".equals(targetType) || "tag".equals(targetType)) && shaMap.containsKey(targetOid)) {
            String mappedTarget = shaMap.get(targetOid);
            if (!mappedTarget.equals(targetOid)) {
                for (int idx = 0; idx < newHeaders.size(); idx++) {
                    if (newHeaders.get(idx).startsWith("object ")) {
                        newHeaders.set(idx, "object " + mappedTarget);
                        changed = true;
                        break;
                    }
                }
            }
        }

        if (!changed) {
            return new BytesRewriteResult(rawTag, false);
        }

        String bodyText = new String(bodyBytes, StandardCharsets.UTF_8);
        String strippedBody = PGP_TAG_SIG_PATTERN.matcher(bodyText).replaceAll("\n");
        if (!strippedBody.equals(bodyText) && !strippedBody.endsWith("\n") && bodyText.endsWith("\n")) {
            strippedBody += "\n";
        }
        byte[] rebuilt = (String.join("\n", newHeaders) + "\n\n" + strippedBody).getBytes(StandardCharsets.UTF_8);
        return new BytesRewriteResult(rebuilt, true);
    }

    public Map<String, GitRawObject> readGitObjectsBatch(Path repoDir, List<String> oids) {
        if (oids == null || oids.isEmpty()) {
            return new LinkedHashMap<>();
        }
        try (Repository repo = gitClient.openBareRepository(repoDir);
             ObjectReader reader = repo.newObjectReader()) {
            return readGitObjectsBatch(reader, oids);
        } catch (IOException e) {
            throw new BusinessException(500, "Failed reading Git objects: " + e.getMessage(), e);
        }
    }

    private Map<String, GitRawObject> readGitObjectsBatch(ObjectReader reader, List<String> oids) throws IOException {
        Map<String, GitRawObject> result = new LinkedHashMap<>();
        if (oids == null || oids.isEmpty()) {
            return result;
        }
        for (String oid : oids) {
            ObjectId objectId;
            try {
                objectId = ObjectId.fromString(oid);
            } catch (IllegalArgumentException e) {
                throw new BusinessException(400, "Invalid Git object id: " + oid, e);
            }
            try {
                ObjectLoader loader = reader.open(objectId);
                result.put(oid, new GitRawObject(Constants.typeString(loader.getType()), loader.getBytes()));
            } catch (MissingObjectException e) {
                throw new BusinessException(500, "Missing Git object: " + oid, e);
            }
        }
        return result;
    }

    public RewriteResult rewriteCommitsAndTags(
            Path repoDir,
            List<String> candidateCommits,
            Map<String, String> upstreamTags,
            Map<String, String> shaMap,
            EmailRewriteRule rule
    ) {
        boolean hasCommits = candidateCommits != null && !candidateCommits.isEmpty();
        boolean hasTags = upstreamTags != null && !upstreamTags.isEmpty();
        if (!hasCommits && !hasTags) {
            return new RewriteResult(0, 0, List.of());
        }

        List<Map.Entry<String, String>> newEntries = new ArrayList<>();
        try (Repository repo = gitClient.openBareRepository(repoDir);
             ObjectReader reader = repo.newObjectReader();
             ObjectInserter inserter = repo.newObjectInserter()) {
            int rewrittenCommits = 0;
            if (hasCommits) {
                rewrittenCommits = rewriteCommitsBatch(reader, inserter, candidateCommits, shaMap, rule, newEntries);
            }
            int rewrittenTags = 0;
            if (hasTags) {
                rewrittenTags = rewriteTags(reader, inserter, upstreamTags, shaMap, rule, newEntries);
            }
            inserter.flush();
            return new RewriteResult(rewrittenCommits, rewrittenTags, newEntries);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException(500, "Failed rewriting Git commits and tags: " + e.getMessage(), e);
        }
    }

    private int rewriteCommitsBatch(
            ObjectReader reader,
            ObjectInserter inserter,
            List<String> commitOids,
            Map<String, String> shaMap,
            EmailRewriteRule rule,
            List<Map.Entry<String, String>> newEntries
    ) throws IOException {
        Map<String, GitRawObject> rawObjects = readGitObjectsBatch(reader, commitOids);
        int rewrittenCount = 0;

        for (String origOid : commitOids) {
            if (shaMap.containsKey(origOid)) {
                continue;
            }
            GitRawObject rawObj = rawObjects.get(origOid);
            if (rawObj == null || !"commit".equals(rawObj.type())) {
                throw new BusinessException(500, "Expected commit object for " + origOid);
            }

            ParsedCommit parsed = parseCommitRaw(rawObj.data());
            for (String parent : parsed.parents()) {
                if (!shaMap.containsKey(parent)) {
                    throw new BusinessException(500,
                            "Parent commit " + parent + " of " + origOid + " not mapped yet");
                }
            }

            boolean rewriteAuthor = rule == null || rule.isRewriteAuthor();
            boolean rewriteCommitter = rule == null || rule.isRewriteCommitter();

            IdentRewriteResult newAuthor = rewriteIdentLine(parsed.authorLine(), "author", rule, rewriteAuthor);
            IdentRewriteResult newCommitter = rewriteIdentLine(parsed.committerLine(), "committer", rule, rewriteCommitter);
            BytesRewriteResult newMsg = rewriteMessageTrailers(parsed.messageBytes(), rule);

            boolean parentsChanged = false;
            for (String parent : parsed.parents()) {
                if (!parent.equals(shaMap.get(parent))) {
                    parentsChanged = true;
                    break;
                }
            }

            if (!parentsChanged
                    && !newAuthor.changed()
                    && !newCommitter.changed()
                    && !parsed.strippedSignatureOrMergetag()
                    && !newMsg.changed()) {
                shaMap.put(origOid, origOid);
                newEntries.add(new AbstractMap.SimpleEntry<>(origOid, origOid));
                continue;
            }

            rewrittenCount++;
            byte[] commitBytes = buildRewrittenCommitBytes(
                    parsed, shaMap, newAuthor.line(), newCommitter.line(), newMsg.bytes());
            String newOid = inserter.insert(Constants.OBJ_COMMIT, commitBytes).name();
            shaMap.put(origOid, newOid);
            newEntries.add(new AbstractMap.SimpleEntry<>(origOid, newOid));
        }

        return rewrittenCount;
    }

    private byte[] buildRewrittenCommitBytes(
            ParsedCommit parsed,
            Map<String, String> shaMap,
            String newAuthor,
            String newCommitter,
            byte[] newMsgBytes
    ) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("tree " + parsed.treeOid() + "\n").getBytes(StandardCharsets.US_ASCII));
        for (String parent : parsed.parents()) {
            out.writeBytes(("parent " + shaMap.get(parent) + "\n").getBytes(StandardCharsets.US_ASCII));
        }
        out.writeBytes((newAuthor + "\n").getBytes(StandardCharsets.UTF_8));
        out.writeBytes((newCommitter + "\n").getBytes(StandardCharsets.UTF_8));
        if (StringUtils.hasText(parsed.encoding())) {
            out.writeBytes(("encoding " + parsed.encoding() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        for (byte[] extra : parsed.extraHeaders()) {
            out.writeBytes(extra);
            out.writeBytes(new byte[]{'\n'});
        }
        out.writeBytes(new byte[]{'\n'});
        out.writeBytes(newMsgBytes);
        return out.toByteArray();
    }

    private int rewriteTags(
            ObjectReader reader,
            ObjectInserter inserter,
            Map<String, String> upstreamTags,
            Map<String, String> shaMap,
            EmailRewriteRule rule,
            List<Map.Entry<String, String>> newEntries
    ) throws IOException {
        List<String> tagOids = upstreamTags.values().stream()
                .filter(oid -> !shaMap.containsKey(oid))
                .distinct()
                .toList();
        if (tagOids.isEmpty()) {
            return 0;
        }

        Map<String, GitRawObject> loaded = new LinkedHashMap<>();
        List<String> pending = new ArrayList<>(tagOids);
        while (!pending.isEmpty()) {
            List<String> batch = pending.stream().filter(o -> !loaded.containsKey(o)).distinct().toList();
            if (batch.isEmpty()) {
                break;
            }
            Map<String, GitRawObject> fetched = readGitObjectsBatch(reader, batch);
            loaded.putAll(fetched);
            pending = new ArrayList<>();
            for (GitRawObject obj : fetched.values()) {
                if ("tag".equals(obj.type())) {
                    int sep = indexOfDoubleNewline(obj.data());
                    byte[] hBytes = sep == -1 ? obj.data() : Arrays.copyOfRange(obj.data(), 0, sep);
                    for (String line : new String(hBytes, StandardCharsets.UTF_8).split("\n")) {
                        if (line.startsWith("object ")) {
                            String inner = line.substring(7).trim();
                            if (!shaMap.containsKey(inner) && !loaded.containsKey(inner)) {
                                pending.add(inner);
                            }
                            break;
                        }
                    }
                }
            }
        }

        int[] rewrittenCounter = new int[]{0};
        Set<String> visiting = new HashSet<>();
        for (String oid : tagOids) {
            resolveTagRecursive(inserter, oid, loaded, shaMap, rule, newEntries, visiting, rewrittenCounter);
        }
        return rewrittenCounter[0];
    }

    private String resolveTagRecursive(
            ObjectInserter inserter,
            String oid,
            Map<String, GitRawObject> loaded,
            Map<String, String> shaMap,
            EmailRewriteRule rule,
            List<Map.Entry<String, String>> newEntries,
            Set<String> visiting,
            int[] rewrittenCounter
    ) throws IOException {
        if (shaMap.containsKey(oid)) {
            return shaMap.get(oid);
        }
        if (!visiting.add(oid)) {
            throw new BusinessException(500, "Cycle detected in annotated tag objects at " + oid);
        }
        try {
            GitRawObject rawObj = loaded.get(oid);
            if (rawObj == null) {
                throw new BusinessException(500, "Missing tag object in loaded batch: " + oid);
            }
            if ("commit".equals(rawObj.type()) || "tree".equals(rawObj.type()) || "blob".equals(rawObj.type())) {
                shaMap.put(oid, oid);
                newEntries.add(new AbstractMap.SimpleEntry<>(oid, oid));
                return oid;
            }
            if (!"tag".equals(rawObj.type())) {
                throw new BusinessException(500, "Unexpected tag target type " + rawObj.type() + " for " + oid);
            }

            int sep = indexOfDoubleNewline(rawObj.data());
            byte[] hBytes = sep == -1 ? rawObj.data() : Arrays.copyOfRange(rawObj.data(), 0, sep);
            String innerOid = "";
            String innerType = "";
            for (String line : new String(hBytes, StandardCharsets.UTF_8).split("\n")) {
                if (line.startsWith("object ")) {
                    innerOid = line.substring(7).trim();
                } else if (line.startsWith("type ")) {
                    innerType = line.substring(5).trim();
                }
            }
            if ("tag".equals(innerType) && !shaMap.containsKey(innerOid)) {
                resolveTagRecursive(inserter, innerOid, loaded, shaMap, rule, newEntries, visiting, rewrittenCounter);
            }

            BytesRewriteResult rewritten = rewriteAnnotatedTagRaw(rawObj.data(), shaMap, rule);
            if (!rewritten.changed()) {
                shaMap.put(oid, oid);
                newEntries.add(new AbstractMap.SimpleEntry<>(oid, oid));
                return oid;
            }

            String newOid = inserter.insert(Constants.OBJ_TAG, rewritten.bytes()).name();
            shaMap.put(oid, newOid);
            newEntries.add(new AbstractMap.SimpleEntry<>(oid, newOid));
            rewrittenCounter[0]++;
            return newOid;
        } finally {
            visiting.remove(oid);
        }
    }

    private static String stripLeadingAt(String s) {
        return s.startsWith("@") ? s.substring(1) : s;
    }

    private static int indexOfByte(byte[] data, byte target, int fromIndex) {
        for (int i = fromIndex; i < data.length; i++) {
            if (data[i] == target) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfDoubleNewline(byte[] data) {
        for (int i = 0; i < data.length - 1; i++) {
            if (data[i] == '\n' && data[i + 1] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static List<byte[]> splitLines(byte[] data) {
        List<byte[]> lines = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '\n') {
                lines.add(Arrays.copyOfRange(data, start, i));
                start = i + 1;
            }
        }
        if (start <= data.length && start < data.length) {
            lines.add(Arrays.copyOfRange(data, start, data.length));
        }
        return lines;
    }

    private static String tryDecodeUtf8(byte[] bytes) {
        try {
            CharBuffer cb = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return cb.toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
