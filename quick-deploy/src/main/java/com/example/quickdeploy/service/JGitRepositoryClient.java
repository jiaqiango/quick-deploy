package com.example.quickdeploy.service;

import com.example.quickdeploy.common.BusinessException;
import com.example.quickdeploy.config.DeployProperties;
import com.example.quickdeploy.model.GitAuthConfig;
import com.example.quickdeploy.model.GitAuthType;
import org.eclipse.jgit.lib.BatchRefUpdate;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectDatabase;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.FetchConnection;
import org.eclipse.jgit.transport.PackLock;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.SshTransport;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 基于 Eclipse JGit 的纯 Java Git 仓库与传输客户端（不依赖宿主机安装 git 命令行）。
 */
@Component
public class JGitRepositoryClient {

    private final DeployProperties properties;

    /**
     * 构造纯 Java Git 客户端。
     *
     * @param properties Quick-Deploy 全局配置属性
     */
    public JGitRepositoryClient(DeployProperties properties) {
        this.properties = properties;
    }

    /**
     * 远程引用推送描述。
     */
    public static class RemotePushSpec {

        private final String srcRef;
        private final String dstRef;
        private final boolean force;

        /**
         * 创建推送或删除引用描述。
         *
         * @param srcRef 本地源引用全名（为 {@code null} 时表示删除远程目标引用）
         * @param dstRef 远程目标引用全名
         * @param force  是否强制推送
         */
        public RemotePushSpec(String srcRef, String dstRef, boolean force) {
            this.srcRef = srcRef;
            this.dstRef = dstRef;
            this.force = force;
        }

        /**
         * 获取本地源引用全名。
         *
         * @return 源引用名，删除操作返回 {@code null}
         */
        public String getSrcRef() {
            return srcRef;
        }

        /**
         * 获取远程目标引用全名。
         *
         * @return 目标引用名
         */
        public String getDstRef() {
            return dstRef;
        }

        /**
         * 是否启用强制覆盖推送。
         *
         * @return 为 {@code true} 时允许非 fast-forward 推送
         */
        public boolean isForce() {
            return force;
        }
    }

    /**
     * 确保目标路径存在且已初始化为 Git 裸仓库。
     *
     * @param repoDir 裸仓库目录
     */
    public void ensureBareRepo(Path repoDir) {
        if (Files.exists(repoDir.resolve("HEAD")) || Files.exists(repoDir.resolve("objects"))) {
            return;
        }
        try {
            Files.createDirectories(repoDir);
            try (Repository repo = new FileRepositoryBuilder()
                    .setGitDir(repoDir.toFile())
                    .setBare()
                    .build()) {
                repo.create(true);
            }
        } catch (IOException e) {
            throw new BusinessException(500, "Failed to initialize bare repository [" + repoDir + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 打开已存在的本地裸仓库实例（调用方负责关闭）。
     *
     * @param repoDir 裸仓库目录
     * @return 已打开的 JGit {@link Repository}
     */
    public Repository openBareRepository(Path repoDir) {
        try {
            return new FileRepositoryBuilder()
                    .setGitDir(repoDir.toFile())
                    .setBare()
                    .setMustExist(true)
                    .build();
        } catch (IOException e) {
            throw new BusinessException(500, "Failed to open bare repository [" + repoDir + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 校验 {@code git bundle} 前置提交并将包内对象解入裸仓库对象库。
     *
     * @param repoDir    裸仓库目录
     * @param bundlePath 待解包的 bundle 文件路径
     */
    public void unbundleAndVerify(Path repoDir, Path bundlePath) {
        String normalizedPath = bundlePath.toAbsolutePath().toString().replace('\\', '/');
        URIish bundleUri = new URIish().setScheme("bundle").setPath(normalizedPath);
        try (Repository repo = openBareRepository(repoDir);
             Transport transport = Transport.open(repo, bundleUri);
             FetchConnection conn = transport.openFetch()) {
            Collection<Ref> bundleRefs = conn.getRefs();
            if (!bundleRefs.isEmpty()) {
                conn.fetch(NullProgressMonitor.INSTANCE, bundleRefs, Collections.emptySet());
                for (PackLock lock : conn.getPackLocks()) {
                    lock.unlock();
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500,
                    "Failed to verify/unbundle git bundle [" + bundlePath.getFileName() + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 校验指定对象 OID 集合是否均已存在于裸仓库对象库中。
     *
     * @param repoDir 裸仓库目录
     * @param oids    40 位十六进制 SHA-1 对象标识集合
     */
    public void verifyObjectsExist(Path repoDir, Collection<String> oids) {
        if (oids == null || oids.isEmpty()) {
            return;
        }
        try (Repository repo = openBareRepository(repoDir)) {
            ObjectDatabase odb = repo.getObjectDatabase();
            for (String oid : oids) {
                ObjectId objectId = parseObjectId(oid);
                if (!odb.has(objectId)) {
                    throw new BusinessException(500, "Missing Git object referenced by manifest: " + oid + " missing");
                }
            }
        } catch (IOException e) {
            throw new BusinessException(500, "Failed verifying Git objects in [" + repoDir + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 按前缀列出本地裸仓库中的引用及其目标 OID。
     *
     * @param repoDir  裸仓库目录
     * @param prefixes 引用前缀列表（如 {@code refs/upstream/}）
     * @return 按引用全名排序的 {@code refname -> oid} 映射
     */
    public Map<String, String> listRefs(Path repoDir, List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> sorted = new TreeMap<>();
        try (Repository repo = openBareRepository(repoDir)) {
            for (String prefix : prefixes) {
                for (Ref ref : repo.getRefDatabase().getRefsByPrefix(prefix)) {
                    if (ref.getObjectId() != null) {
                        sorted.put(ref.getName(), ref.getObjectId().name());
                    }
                }
            }
        } catch (IOException e) {
            throw new BusinessException(500, "Failed to list refs in [" + repoDir + "]: " + e.getMessage(), e);
        }
        return new LinkedHashMap<>(sorted);
    }

    /**
     * 原子批量更新或删除裸仓库中的引用。
     *
     * @param repoDir 裸仓库目录
     * @param updates 待更新或新建的 {@code refname -> oid} 映射
     * @param deletes 待删除的引用全名集合
     */
    public void updateRefsBatch(Path repoDir, Map<String, String> updates, Collection<String> deletes) {
        boolean noUpdates = updates == null || updates.isEmpty();
        boolean noDeletes = deletes == null || deletes.isEmpty();
        if (noUpdates && noDeletes) {
            return;
        }

        try (Repository repo = openBareRepository(repoDir)) {
            List<ReceiveCommand> commands = new ArrayList<>();
            if (!noUpdates) {
                for (Map.Entry<String, String> entry : updates.entrySet()) {
                    Ref existing = repo.exactRef(entry.getKey());
                    ObjectId oldId = existing != null && existing.getObjectId() != null
                            ? existing.getObjectId()
                            : ObjectId.zeroId();
                    ObjectId newId = parseObjectId(entry.getValue());
                    if (!oldId.equals(newId)) {
                        commands.add(new ReceiveCommand(oldId, newId, entry.getKey()));
                    }
                }
            }
            if (!noDeletes) {
                for (String refName : deletes) {
                    Ref existing = repo.exactRef(refName);
                    if (existing != null && existing.getObjectId() != null) {
                        commands.add(new ReceiveCommand(existing.getObjectId(), ObjectId.zeroId(), refName));
                    }
                }
            }
            if (commands.isEmpty()) {
                return;
            }

            BatchRefUpdate batch = repo.getRefDatabase().newBatchUpdate();
            batch.setAllowNonFastForwards(true);
            batch.addCommand(commands);
            try (RevWalk walk = new RevWalk(repo)) {
                batch.execute(walk, NullProgressMonitor.INSTANCE);
            }
            for (ReceiveCommand cmd : commands) {
                if (cmd.getResult() != ReceiveCommand.Result.OK) {
                    throw new BusinessException(500,
                            "Failed updating ref [" + cmd.getRefName() + "]: " + cmd.getResult()
                                    + (StringUtils.hasText(cmd.getMessage()) ? " (" + cmd.getMessage() + ")" : ""));
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException(500, "Failed batch ref update in [" + repoDir + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 按拓扑逆序（父提交先于子提交）遍历指定引用集合的未映射提交列表。
     *
     * @param repoDir             裸仓库目录
     * @param startRefs           起点引用全名集合
     * @param uninterestingPrefix 需要排除的已处理引用前缀（可为 {@code null}）
     * @return 按拓扑父先子后排序的提交 SHA 列表
     */
    public List<String> revListTopoReverse(Path repoDir, Collection<String> startRefs, String uninterestingPrefix) {
        if (startRefs == null || startRefs.isEmpty()) {
            return List.of();
        }
        try (Repository repo = openBareRepository(repoDir);
             RevWalk revWalk = new RevWalk(repo)) {
            revWalk.sort(RevSort.TOPO);
            revWalk.sort(RevSort.REVERSE, true);

            for (String refName : startRefs) {
                Ref ref = repo.exactRef(refName);
                if (ref != null && ref.getObjectId() != null) {
                    RevCommit commit = peelToCommit(revWalk, ref.getObjectId());
                    if (commit != null) {
                        revWalk.markStart(commit);
                    }
                }
            }
            if (StringUtils.hasText(uninterestingPrefix)) {
                for (Ref mappedRef : repo.getRefDatabase().getRefsByPrefix(uninterestingPrefix)) {
                    if (mappedRef.getObjectId() != null) {
                        RevCommit commit = peelToCommit(revWalk, mappedRef.getObjectId());
                        if (commit != null) {
                            revWalk.markUninteresting(commit);
                        }
                    }
                }
            }

            List<String> commitOids = new ArrayList<>();
            for (RevCommit commit : revWalk) {
                commitOids.add(commit.getId().name());
            }
            return commitOids;
        } catch (IOException e) {
            throw new BusinessException(500, "Failed traversing commit history in [" + repoDir + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 通过纯 Java 协议探测目标远端 Git 仓库的分支与 Tag 引用。
     *
     * @param repoDir       本地裸仓库目录
     * @param targetRepoUrl 目标 Git 仓库地址
     * @param auth          目标仓库认证配置
     * @return 远端引用名到目标 OID 的映射（仅包含 {@code refs/heads/*} 与 {@code refs/tags/*}）
     */
    public Map<String, String> listRemoteRefs(Path repoDir, String targetRepoUrl, GitAuthConfig auth) {
        try (Repository repo = openBareRepository(repoDir);
             Transport transport = openTransport(repo, targetRepoUrl, auth);
             FetchConnection conn = transport.openFetch()) {
            Map<String, String> refs = new LinkedHashMap<>();
            for (Ref ref : conn.getRefs()) {
                String name = ref.getName();
                if ((name.startsWith("refs/heads/") || name.startsWith("refs/tags/")) && ref.getObjectId() != null) {
                    refs.put(name, ref.getObjectId().name());
                }
            }
            return refs;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500,
                    "Failed listing remote refs from [" + targetRepoUrl + "]: " + e.getMessage(), e);
        }
    }

    /**
     * 通过纯 Java 协议将本地引用推送或删除至远端 Git 仓库。
     *
     * @param repoDir       本地裸仓库目录
     * @param targetRepoUrl 目标 Git 仓库地址
     * @param auth          目标仓库认证配置
     * @param pushSpecs     待执行的推送与删除引用列表
     */
    public void pushRefs(Path repoDir, String targetRepoUrl, GitAuthConfig auth, List<RemotePushSpec> pushSpecs) {
        if (pushSpecs == null || pushSpecs.isEmpty()) {
            return;
        }
        try (Repository repo = openBareRepository(repoDir);
             Transport transport = openTransport(repo, targetRepoUrl, auth)) {
            List<RemoteRefUpdate> updates = new ArrayList<>(pushSpecs.size());
            for (RemotePushSpec spec : pushSpecs) {
                updates.add(new RemoteRefUpdate(
                        repo,
                        spec.getSrcRef(),
                        spec.getDstRef(),
                        spec.isForce(),
                        null,
                        null
                ));
            }
            PushResult result = transport.push(NullProgressMonitor.INSTANCE, updates);
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                RemoteRefUpdate.Status status = update.getStatus();
                if (status != RemoteRefUpdate.Status.OK
                        && status != RemoteRefUpdate.Status.UP_TO_DATE
                        && status != RemoteRefUpdate.Status.NON_EXISTING) {
                    String detail = StringUtils.hasText(update.getMessage()) ? " (" + update.getMessage() + ")" : "";
                    throw new BusinessException(500,
                            "Git push rejected for ref [" + update.getRemoteName() + "]: " + status + detail);
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(500,
                    "Failed pushing refs to [" + targetRepoUrl + "]: " + e.getMessage(), e);
        }
    }

    private Transport openTransport(Repository repo, String targetRepoUrl, GitAuthConfig auth)
            throws URISyntaxException, IOException {
        URIish uri = new URIish(targetRepoUrl);
        Transport transport = Transport.open(repo, uri);
        int timeoutSeconds = (int) Math.max(30L, Math.min(Integer.MAX_VALUE, properties.getGitCommandTimeoutSeconds()));
        transport.setTimeout(timeoutSeconds);
        configureTransportAuth(transport, auth);
        return transport;
    }

    private void configureTransportAuth(Transport transport, GitAuthConfig auth) {
        if (auth == null || auth.getAuthType() == null || auth.getAuthType() == GitAuthType.NONE) {
            return;
        }
        if (auth.getAuthType() == GitAuthType.HTTPS_TOKEN) {
            if (!StringUtils.hasText(auth.getHttpsToken())) {
                throw new BusinessException(400, "httpsToken is required when authType=HTTPS_TOKEN");
            }
            String user = StringUtils.hasText(auth.getHttpsUsername()) ? auth.getHttpsUsername().trim() : "git";
            String token = auth.getHttpsToken();
            transport.setCredentialsProvider(new UsernamePasswordCredentialsProvider(user, token));
            if (transport instanceof TransportHttp) {
                TransportHttp httpTransport = (TransportHttp) transport;
                httpTransport.setUseSmartHttp(true);
                httpTransport.setPreemptiveBasicAuthentication(user, token);
            }
        } else if (auth.getAuthType() == GitAuthType.SSH_KEY) {
            if (!StringUtils.hasText(auth.getSshPrivateKeyPath())) {
                throw new BusinessException(400, "sshPrivateKeyPath is required when authType=SSH_KEY");
            }
            if (transport instanceof SshTransport) {
                SshTransport sshTransport = (SshTransport) transport;
                sshTransport.setSshSessionFactory(
                        new JschGitSshSessionFactory(auth, properties.getSshConnectTimeoutMs()));
            }
        }
    }

    private static RevCommit peelToCommit(RevWalk revWalk, ObjectId objectId) throws IOException {
        RevObject parsed = revWalk.parseAny(objectId);
        RevObject peeled = revWalk.peel(parsed);
        if (peeled instanceof RevCommit) {
            return (RevCommit) peeled;
        }
        return null;
    }

    private static ObjectId parseObjectId(String oid) {
        try {
            return ObjectId.fromString(oid);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "Invalid Git object id: " + oid, e);
        }
    }
}
