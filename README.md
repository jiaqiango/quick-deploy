# Quick-Deploy (内网源码上传、本地编译与 SFTP/SSH 远程部署服务)

## 插件式不停机发布

选择 `deploymentMode: "REMOTE_PLUGIN"` 后，Quick-Deploy 会通过现有 SSH/SFTP 通道安装一个独立的 Java 插件。目标机每个部署账号运行一份常驻插件，各项目使用各自固定的 HTTP 入口端口。发布业务应用时插件保持运行，无需业务项目引入依赖或安装 Nginx。

Java 发布按“启动候选实例 → HTTP 就绪检查 → 切换入口 → 观察新版本 → 等待旧请求完成 → 停止旧实例”执行。切流前检查失败保留旧版本；切流后观察失败恢复旧入口。前端先完整解压、校验到独立版本目录，再切换目录，旧页面仍可读取历史哈希资源。

### 构建与首次接入

```bash
# 在源码目录构建控制台和插件；Maven 参数会原样传给两个构建
bash package-dist.sh -DskipTests
# 内网已有依赖缓存时可添加 -o
# bash package-dist.sh -o -DskipTests

mkdir -p /opt/apps/quick-deploy
tar -xzf target/quick-deploy-distribution.tar.gz -C /opt/apps/quick-deploy
cd /opt/apps/quick-deploy
bash start.sh start
```

发行目录包含控制台 JAR、`start.sh` 和 `plugins/quick-deploy-remote-plugin.jar`。控制台通过 `quick-deploy.remote-plugin-jar` 指定插件包，默认值为 `./plugins/quick-deploy-remote-plugin.jar`。单独执行根目录 `mvn package` 仍只构建原有控制台 JAR。

在页面新建项目时选择“远程插件 · 不停机发布”，填写目标节点和固定访问端口，Java 项目还需填写实际可用的就绪检查路径。保存后进入项目工作台，依次操作“安装并启动插件”“检查插件”“发布”。部署记录会自动显示候选启动、检查、切流和排空阶段。

**首次接入需要一次入口调整**：让客户端或现有网关访问插件的 `entryPort`（1024–65535）。该端口必须空闲，若仍由原应用占用，需先安排首次迁移；插件不会强行停止、接管未受管的进程。后续发布和回滚继续使用同一个入口。

目标机需要 Linux/WSL、可运行插件的 Java 17+、部署目录写权限，以及短暂同时运行两个业务 JVM 的内存。插件入口提供 HTTP；已有 HTTPS 网关继续处理 TLS 和证书。使用 HTTPS 网关时，在节点的 `trustedProxyAddresses` 填写其实际连接来源 IP，插件仅接纳这些来源提供的协议和主机转发信息；直接使用 HTTP 时保留空列表。插件控制命令经 SSH 和受限权限的本地 Unix Socket 传递。

生产环境应由独立于控制台的进程管理方式托管插件。特别是 `LOCAL` 节点：由 systemd 托管的控制台启动插件后，插件可能仍属于控制台的 cgroup；控制台停止时会被一并清理。`nohup` 不提供开机自启或 cgroup 隔离，插件自身重启不在业务发布不停机保证内。

### 项目配置示例

```json
{
  "projectId": "order-service",
  "name": "订单服务",
  "buildTool": "MAVEN",
  "deploymentMode": "REMOTE_PLUGIN",
  "readinessPath": "/actuator/health/readiness",
  "jvmOpts": "-Xms256m -Xmx512m",
  "appArgs": "--spring.profiles.active=prod",
  "remoteServers": [{
    "serverId": "node-1",
    "nodeType": "SSH",
    "host": "192.168.10.21",
    "port": 22,
    "username": "appuser",
    "authType": "PRIVATE_KEY",
    "privateKeyPath": "/home/deploy/.ssh/id_ed25519",
    "remoteDeployDir": "/opt/apps/order-service",
    "remoteJavaBin": "java",
    "pluginJavaBin": "java",
    "entryPort": 8080,
    "trustedProxyAddresses": []
  }]
}
```

`readinessPath` 必须是候选应用实际提供、无需登录且就绪时返回 HTTP 200 的路径，插件不会为业务应用创建该接口。默认连续三次 HTTP 200 才切流，启动等待最多 120 秒，切流后观察 10 秒，旧请求排空等待 60 秒。业务应用端口由插件分配并绑定 loopback，访问业务请使用固定入口端口。

排空超时不会强杀旧实例：新版本继续提供服务，记录标记旧实例待回收；旧请求完成、旧实例安全退出前不复用该槽位。业务会话、数据库变更、定时任务和消息消费须支持两个版本短暂并存。

前端将 `buildTool` 改为 `STATIC`，上传包含 `index.html` 的 `dist.zip`；同样配置 `entryPort` 和 `pluginJavaBin`，无需填写就绪路径。JS/CSS 等可变资源需使用内容哈希文件名，历史资源不会自动清理；相同资源路径对应不同内容的冲突包会被拒绝。HTML 不长期缓存，普通资源找不到时返回 404，不把缺失 JS/CSS 当作 SPA 页面。静态入口只提供前端文件；前端使用同源 `/api` 等地址时，应由已有网关把这些路径转发到后端固定入口，或在前端构建配置中设置后端地址。

### 插件与部署记录 API

以下接口沿用 `X-Deploy-Token`，响应仍为 `ApiResponse`。已有 `/deploy`、`/restart`、`/status`、`/logs`、pipeline 和自动部署均按项目发布模式执行；指定历史 `buildId` 即可回滚。

```bash
# 安装/启动所有节点插件，也可添加 ?serverId=node-1
curl -X POST http://127.0.0.1:9090/api/projects/order-service/plugin/install
curl http://127.0.0.1:9090/api/projects/order-service/plugin/status

# 发起部署，调用保持同步；目标机任务独立于 SSH 请求执行
curl -X POST http://127.0.0.1:9090/api/projects/order-service/deploy \
  -H 'Content-Type: application/json' -d '{}'

# 请求或 SSH 断开后，通过记录中的部署编号核验结果，避免重复提交
curl http://127.0.0.1:9090/api/projects/order-service/deployments
curl http://127.0.0.1:9090/api/projects/order-service/deployments/DEPLOYMENT_ID
```

历史配置缺省为 `RESTART`，继续采用下文原有重启流程；不会因为升级控制台自动改变线上入口。插件模式不执行原有 `customRestartCommand` / `customStopCommand`。插件自身升级、Quick-Deploy 自更新、WebSocket/无限长连接和主机故障高可用不属于本轮不停机保证，普通 HTTP 和网页发布是验收范围。

---

针对**网络受限/内网隔离环境**设计的轻量级 Java 持续构建与远程部署服务：
1. **接口上传源码**：通过 REST API 上传 `.zip` 源码包至编译服务器。
2. **编译机本地打包**：在编译机调用 Maven / Gradle（支持内网 `settings.xml` 与 `-o` 离线构建）生成可执行 JAR/WAR 并归档。
3. **SFTP 分发 + SSH 远程重启**：通过 **SFTP** 将编译产物上传到一台或多台目标服务器，并通过 **SSH** 在远程服务器上完成优雅停机、启动新进程、存活检查及远程日志查看。

---

## 一、核心架构与特性

```mermaid
flowchart LR
    A["客户端 (curl / Postman)"] -->|1. 上传源码 ZIP| B["Quick-Deploy 编译部署服务"]
    B -->|2. Maven / Gradle 编译归档| C["编译机本地仓库 (releases/buildId)"]
    C -->|3. SFTP 上传 JAR| D["目标应用服务器 Node-1..N"]
    B -->|4. SSH 远程重启 / 查状态 / 查日志| D
```

1. **现代 SSH2 / SFTP 协议支持 (`com.github.mwiede:jsch`)**：
   - 完整兼容 OpenSSH 8+/9+ 的现代密钥交换与签名算法（`rsa-sha2-256/512`、`ed25519` 等），支持 **密码 (`PASSWORD`)** 与 **私钥 (`PRIVATE_KEY`)** 两种认证方式。
2. **支持单机或多节点集群部署 (`remoteServers`)**：
   - 一个项目可配置 1 个或多个目标节点，发布时自动同步产物并滚动重启，也可指定 `serverId` 只操作某一个节点。
   - 每个节点通过 `nodeType` 选择部署位置：`SSH`（默认，远程服务器，SFTP + SSH）或 `LOCAL`（Quick-Deploy 服务所在本机，直接复制产物 + 本机 bash 执行，无需 SSH 账号密码）。两种节点共用同一套启停脚本与目录结构，可与远程节点混用。
3. **两种重启策略（自动托管 / 自定义脚本）**：
   - **默认内置托管模式**（无需在目标节点编写任何脚本）：自动管理 `{remoteDeployDir}/run/app.pid`，先执行 `kill -15` 优雅停机并等待，超时后 `kill -9`，随后执行 `nohup java [jvmOpts] -jar ... >> app.log 2>&1 &` 后台启动，并等待 `startupVerifySeconds` 校验 PID 存活（若启动秒退则自动抓取 `app.log` 末尾报错返回给接口调用方）。
   - **自定义重启脚本模式**（配置 `customRestartCommand`）：产物投放完成后，自动更新软链接 `{remoteDeployDir}/{jarName}` 指向最新构建版本，并在目标节点执行用户指定的重启命令（如 `systemctl restart order-service` 或 `sh /opt/apps/order/restart.sh`）。
4. **不可变版本归档与一键回滚**：
   - 编译机与目标节点均按 `releases/{buildId}/` 隔离存放每次构建的 JAR 包，调用 `/deploy` 接口传入历史 `buildId` 即可一键回滚。

---

## 二、目录结构设计

### 1. 编译服务器本地目录 (`workspaces/`)
```text
workspaces/
  └── order-service/
        ├── project.json                # 项目与远程 SSH 服务器配置元数据
        ├── archives/                   # 上传的历史源码包 (source-{version}.zip)
        ├── src/                        # 解压出的源码编译工作区
        ├── builds/
        │     └── b20261026_160000_123/
        │           ├── build.json      # 构建记录详情
        │           └── build.log       # Maven/Gradle 编译输出日志
        └── releases/
              └── b20261026_160000_123/
                    └── order-1.0.jar   # 编译机归档的构建产物
```

### 2. 目标节点部署目录 (`{remoteDeployDir}`)

> 远程 SSH 节点与本机节点 (`nodeType: LOCAL`) 的目录结构完全相同，区别只是产物投放方式（SFTP 上传 / 本机复制）。
```text
/opt/apps/order-service/                # 目标服务器上的 remoteDeployDir
  ├── order-1.0.jar                     # 指向当前激活构建产物的软链接（方便自定义脚本引用）
  ├── releases/
  │     └── b20261026_160000_123/
  │           └── order-1.0.jar         # SFTP 上传的指定版本 JAR 包
  ├── run/
  │     ├── app.pid                     # 远程 Java 进程 PID
  │     └── current.build               # 当前运行的构建号 (buildId)
  └── logs/
        └── app.log                     # 远程应用运行日志
```

---

## 三、REST API 接口调用流程示例 (`curl`)

### 1. 注册项目及部署目标节点配置 (`POST /api/projects`)

```bash
curl -X POST http://127.0.0.1:9090/api/projects \
  -H "Content-Type: application/json" \
  -d '{
    "projectId": "order-service",
    "name": "订单核心服务",
    "buildTool": "MAVEN",
    "buildArgs": "clean package -DskipTests",
    "offlineBuild": false,
    "mavenSettingsPath": "/opt/maven/conf/settings-intranet.xml",
    "jvmOpts": "-Xms512m -Xmx1024m -XX:+UseG1GC",
    "appArgs": "--spring.profiles.active=prod --server.port=8081",
    "remoteServers": [
      {
        "serverId": "node-1",
        "nodeType": "SSH",
        "host": "192.168.10.21",
        "port": 22,
        "username": "appuser",
        "authType": "PASSWORD",
        "password": "YourSshPassword123",
        "remoteDeployDir": "/opt/apps/order-service",
        "remoteJavaBin": "/usr/local/jdk17/bin/java",
        "customRestartCommand": ""
      }
    ]
  }'
```
> 若使用 SSH 免密私钥登录，可将 `"authType"` 设为 `"PRIVATE_KEY"`，并填写 `"privateKeyPath": "/root/.ssh/id_rsa"`。

#### 本地节点部署 (`nodeType: "LOCAL"`)

部署位置也可以直接选本机：产物不走 SFTP 而是复制到本机目录，启停脚本由本机 bash 执行，**不需要 host / 用户名 / 密码 / 私钥**，适合本机没有 sshd 或不想为 localhost 维护凭据的场景。

```bash
curl -X POST http://127.0.0.1:9090/api/projects \
  -H "Content-Type: application/json" \
  -d '{
    "projectId": "local-demo",
    "name": "本机演示服务",
    "buildTool": "MAVEN",
    "jvmOpts": "-Xms256m -Xmx512m",
    "appArgs": "--server.port=8081",
    "remoteServers": [
      {
        "serverId": "local-1",
        "nodeType": "LOCAL",
        "remoteDeployDir": "/opt/apps/local-demo",
        "remoteJavaBin": "/usr/local/jdk17/bin/java"
      }
    ]
  }'
```

- `nodeType` 缺省为 `SSH`，历史配置无需改动；`remoteServers` 里可以本机节点与远程节点混用，`/deploy`、`/restart`、`/stop`、`/status`、`/logs` 与回滚用法完全一致。
- 服务端会把本机节点的 `host` 归一化为 `localhost`、`username` 记为当前运行账号、`port` 置 0，并清空传入的 SSH 凭据字段。
- `remoteDeployDir` 必须是本机**绝对路径**，且不能是 `/`、`/etc`、`/usr`、`/var`、`/home` 等系统目录（静态包替换会清空该目录下的原有文件）。目录结构与远程节点一致：`releases/{buildId}/`、`run/app.pid`、`run/current.build`、`logs/app.log`。
- 本机节点依赖 `bash`，仅支持 Linux / macOS / WSL；服务运行在 Windows 上时请使用 SSH 远程节点。进程以运行 Quick-Deploy 的账号启动，请确保该账号对部署目录有读写权限。

### 2. 分步调用：上传源码 -> 编译 -> SFTP上传并SSH重启

#### (1) 上传源码包 (`POST /api/projects/{projectId}/upload`)
```bash
curl -X POST "http://127.0.0.1:9090/api/projects/order-service/upload?version=v1.0.1" \
  -F "file=@./order-service-src.zip"
```

#### (2) 编译源码 (`POST /api/projects/{projectId}/build`)
```bash
# autoDeploy=true 时编译成功后自动触发 SFTP 上传 + SSH 重启；设为 false 则仅编译归档
curl -X POST http://127.0.0.1:9090/api/projects/order-service/build \
  -H "Content-Type: application/json" \
  -d '{
    "async": false,
    "autoDeploy": false
  }'
```

#### (3) SFTP 上传并 SSH 远程重启部署 (`POST /api/projects/{projectId}/deploy`)
```bash
# 默认将最新一次成功的构建产物通过 SFTP 上传至所有远程节点并 SSH 重启
curl -X POST http://127.0.0.1:9090/api/projects/order-service/deploy \
  -H "Content-Type: application/json" \
  -d '{}'

# 指定历史 buildId 一键回滚到指定节点 (可选 serverId)
curl -X POST http://127.0.0.1:9090/api/projects/order-service/deploy \
  -H "Content-Type: application/json" \
  -d '{
    "buildId": "b20261026_153000_001",
    "serverId": "node-1"
  }'
```

### 3. 一键全链路接口：上传源码 + 编译 + SFTP上传 + SSH重启 (`POST /api/projects/{projectId}/pipeline`)

```bash
curl -X POST "http://127.0.0.1:9090/api/projects/order-service/pipeline?version=v1.0.2" \
  -F "file=@./order-service-src.zip"
```

### 4. SSH 远程状态检查、远程日志查看与远程启停

```bash
# 通过 SSH 检查所有目标服务器上的进程存活状态、远程 PID、运行时长及启动命令
curl http://127.0.0.1:9090/api/projects/order-service/status

# 通过 SSH 实时拉取远程服务器上的应用日志末尾 200 行 (可指定 serverId)
curl "http://127.0.0.1:9090/api/projects/order-service/logs?serverId=node-1&lines=200"

# 通过 SSH 远程重启应用
curl -X POST "http://127.0.0.1:9090/api/projects/order-service/restart?serverId=node-1"

# 通过 SSH 远程停止应用
curl -X POST "http://127.0.0.1:9090/api/projects/order-service/stop?serverId=node-1"
```

---

## 四、前端编译产物 (`STATIC` dist.zip) 推送与部署

当项目类型 `buildTool` 配置为 `"STATIC"` 时，系统支持直接上传前端编译好的静态包（如 `dist.zip`），无需本地编译，将产物投放到目标节点并自动解压覆盖站点目录（支持自动剥离外层单目录 `dist/`，并兼容 `unzip` / `python3` / `python` / `jar` 解压及历史版本一键回滚）。目标节点同样支持 `nodeType: "LOCAL"` 本机部署，例如把 `remoteDeployDir` 指向本机的 Nginx 站点目录。

### 1. 注册前端静态项目 (`POST /api/projects`)
```bash
curl -X POST http://127.0.0.1:9090/api/projects \
  -H "Content-Type: application/json" \
  -d '{
    "projectId": "demo-web",
    "name": "前端管理后台静态站点",
    "buildTool": "STATIC",
    "remoteServers": [
      {
        "serverId": "web-node-1",
        "host": "192.168.10.21",
        "port": 22,
        "username": "root",
        "authType": "PASSWORD",
        "password": "YourSshPassword123",
        "remoteDeployDir": "/usr/share/nginx/html/demo-web",
        "customRestartCommand": ""
      }
    ]
  }'
```
> 若发布后需要重载 Nginx，可在 `customRestartCommand` 中填写 `"nginx -s reload"`，留空则仅替换静态文件。

### 2. 一键上传并发布前端 `dist.zip` (`POST /api/projects/{projectId}/pipeline`)
```bash
curl -X POST "http://127.0.0.1:9090/api/projects/demo-web/pipeline?version=v1.0.0" \
  -F "file=@./dist.zip"
```

### 3. 前端版本一键回滚 (`POST /api/projects/{projectId}/deploy`)
```bash
curl -X POST http://127.0.0.1:9090/api/projects/demo-web/deploy \
  -H "Content-Type: application/json" \
  -d '{
    "buildId": "b20261104_142000_001"
  }'
```

---

## 五、网络隔离 Git 持续增量同步与内网邮箱替换（方案 B）

针对**外网源 Git 与内网私有 Git 网络隔离、且内外网用户邮箱不一致**的场景，系统提供了「外网增量 `git bundle` 导出 + 内网接收改写邮箱并推送私有 Git」全套方案：

```mermaid
flowchart LR
    A["外网源 Git"] -->|"git fetch (+heads/+tags)"| B["外网导出端 (git_bundle_exporter.py)"]
    B -->|"生成序号包 sync-000001-full.zip / inc.zip"| C["目录摆渡 / HTTP 上传"]
    C -->|"inbox 自动扫描 或 POST /api/git-mirrors/{id}/import"| D["内网 quick-deploy"]
    D -->|"refs/upstream/* 隔离校验<br/>增量改写 Commit/Tag 邮箱 + sha-map.tsv"| E["refs/rewritten/*"]
    E -->|"仅推送改写后分支/Tag"| F["内网私有 Git 仓库"]
```

- **外网导出脚本**（零依赖 Python 3 + `git`）：位于 `git-sync/git_bundle_exporter.py`（配置示例 `git-sync/exporter-config.example.json`），支持 `export`、`watch`（持续轮询）与 `status`。
- **内网双命名空间增量改写**：
  - 历史已同步的 Commit SHA 通过 `workspaces/git-mirrors/{mirrorId}/sha-map.tsv` 持久化固定，后续增量同步天然保持 fast-forward 推送，不反复重写全库历史；
  - 支持精确映射（`exactEmailMap`，可同时修正姓名）、域名替换（`domainMap`）、兜底策略（`REPLACE_DOMAIN` / `FIXED` / `KEEP`），以及可选 Commit Message Trailer 替换（`rewriteTrailers`），并自动剥离改写后失效的 PGP 签名。
  - 若单独在无 JDK 的内网机运行，也可直接使用独立内网脚本 `git-sync/git_bundle_importer.py`（配置示例 `git-sync/importer-config.example.json`）。

### 1. 注册内网 Git 镜像及邮箱替换规则 (`POST /api/git-mirrors`)
```bash
curl -X POST http://127.0.0.1:9090/api/git-mirrors \
  -H "Content-Type: application/json" \
  -d '{
    "mirrorId": "order-service",
    "name": "订单服务私有 Git 镜像",
    "targetRepoUrl": "ssh://git@gitlab.corp.internal:2222/team/order-service.git",
    "targetAuth": {
      "authType": "SSH_KEY",
      "sshPrivateKeyPath": "/root/.ssh/id_ed25519_gitlab"
    },
    "autoWatchInbox": true,
    "syncTags": true,
    "pruneTargetRefs": true,
    "forcePush": true,
    "emailRewriteRule": {
      "exactEmailMap": {
        "alice@gmail.com": { "email": "alice.zhang@corp.internal", "name": "Alice Zhang" }
      },
      "domainMap": {
        "vendor-ext.com": "corp.internal"
      },
      "fallbackMode": "REPLACE_DOMAIN",
      "fallbackDomain": "sync.corp.internal",
      "rewriteAuthor": true,
      "rewriteCommitter": true,
      "rewriteTagger": true,
      "rewriteTrailers": true
    }
  }'
```

### 2. 外网持续导出增量包
```bash
# 单次导出（首次自动生成 sync-000001-full.zip，后续自动生成 inc.zip）
python3 git-sync/git_bundle_exporter.py --config git-sync/exporter-config.example.json export

# 持续守护轮询导出（可配置 uploadUrl 直接推送 HTTP 接口，或输出到摆渡目录）
python3 git-sync/git_bundle_exporter.py --config git-sync/exporter-config.example.json watch --interval 60
```

### 3. 内网收包、状态查询与邮箱规则重放
- **目录摆渡自动导入**：将外网生成的 `sync-*.zip` 放入 `workspaces/git-mirrors/{mirrorId}/inbox/`（或自定义 `inboxDir`），`quick-deploy` 定时任务按 `seq` 顺序自动导入改写并推送。
- **HTTP 手动/接口上传导入**：
  ```bash
  curl -X POST http://127.0.0.1:9090/api/git-mirrors/order-service/import \
    -F "file=@./sync-000001-full.zip"
  ```
- **手动触发扫描 / 修改邮箱规则后全量重放 / 查看记录与日志**：
  ```bash
  curl -X POST http://127.0.0.1:9090/api/git-mirrors/order-service/scan-inbox
  curl -X POST http://127.0.0.1:9090/api/git-mirrors/order-service/rebuild
  curl http://127.0.0.1:9090/api/git-mirrors/order-service/records
  curl "http://127.0.0.1:9090/api/git-mirrors/order-service/logs?lines=200"
  ```

---

## 六、Web 数据库连接与只读查询

启动服务后访问 `http://127.0.0.1:9090/databases.html`，或点击顶部导航中的“数据库查询”。

1. 点击“新增”，填写连接 ID、名称、类型（MySQL / PostgreSQL / Oracle）、主机、端口、数据库名（Oracle 填服务名或 SID）及账号密码。数据库必须能从 Quick-Deploy 服务端访问。
2. 点击“测试连接”确认配置；测试不会保存配置。点击“保存”后，连接会在服务重启后保留。
3. 左侧列出可访问的用户表和视图，支持按表名或 Schema 筛选。点击表名即可预览数据。
4. 在 SQL 编辑框中输入单条 `SELECT` 或 `WITH ... SELECT`，点击“执行查询”或按 `Ctrl / ⌘ + Enter`。结果显示列名、数据、返回行数和耗时；空值显示为 `NULL`。

请使用专用数据库只读账号。服务按所选数据库方言解析 SQL 结构，支持多表 JOIN、关联子查询、多层 CTE、UNION、CASE、聚合与窗口函数；按语句和表达式类型拦截写入、锁表、多语句、变量赋值及已知有副作用的函数。查询始终运行在只读事务内，结束后回滚并关闭连接。账号权限仍是限制自定义函数等能力的依据。

支持 Oracle `/*+ ... */` Hint、`--(...)` 无空格行注释、`q'[...]'` 替代引号，以及 PostgreSQL 美元引号和 `E'...'` 字符串。MySQL 执行型注释及会话变量仍禁止；MySQL 行注释 `--` 后需有空白，字符串中的反斜杠转义因依赖服务端 SQL_MODE 仍不支持，可使用成对引号或 `CHAR()`。SQL 最大 50000 字符、括号嵌套最多 128 层；未被解析器支持的语法会返回解析错误，不能绕过只读校验。

连接超时为 10 秒，查询和网络读超时为 30 秒。默认返回 200 行，可调整为 1–1000 行；最多返回 200 列，每个字段展示约 4000 字符，结果总字符数约 200 万，达到上限时页面提示截断。二进制字段显示为 Base64。表列表最多支持 5000 项，更多表可通过 SQL 筛选系统目录。

连接配置存储在 `{quick-deploy.workspace-root}/.database-connections/connections.json`，密码以明文保存在服务端文件中，支持 POSIX 权限的平台会将目录设为 `0700`、文件设为 `0600`。接口不返回密码；编辑时省略 `password` 保留原密码，传入空字符串则清空。页面提供“清空已保存的密码”选项。删除连接只删除本地配置。

接口统一使用现有的 `X-Deploy-Token` 校验（通过 `quick-deploy.api-token` 配置）。

执行查询时 SQL 不以明文出现在 HTTP 报文中：请求体使用 `sqlBase64` 字段，内容为 SQL 原文的 UTF-8 Base64 编码，服务端解码后再做只读校验与执行。旧的明文 `sql` 字段不再接受，传入会返回 400 并提示改用 `sqlBase64`；编码非法同样返回 400。Base64 只是传输编码而非加密，链路机密性仍需 HTTPS。

| 方法 | 路径 | 功能 |
| --- | --- | --- |
| GET | `/api/databases` | 查询连接配置，隐藏密码 |
| POST | `/api/databases` | 新增或更新连接 |
| DELETE | `/api/databases/{id}` | 删除连接配置 |
| POST | `/api/databases/test` | 测试提交的连接配置，不保存 |
| GET | `/api/databases/{id}/tables` | 查询用户表和视图 |
| POST | `/api/databases/{id}/query` | 执行只读查询，SQL 以 `sqlBase64` 传输 |

保存连接的请求示例（不传 `port` 时使用 MySQL `3306` / PostgreSQL `5432` / Oracle `1521`）：

```json
{
  "connectionId": "order-db",
  "name": "订单只读库",
  "type": "MYSQL",
  "host": "192.168.10.20",
  "port": 3306,
  "database": "orders",
  "username": "readonly_user",
  "password": "your-password"
}
```

执行查询的请求示例（`sqlBase64` = SQL 原文的 UTF-8 Base64，报文中不出现 SQL 明文）：

```bash
SQL_B64=$(printf '%s' "SELECT id, status FROM orders WHERE status = 'PAID'" | base64 -w 0)
curl -X POST http://127.0.0.1:9090/api/databases/order-db/query \
  -H "Content-Type: application/json" \
  -H "X-Deploy-Token: your-token" \
  -d "{\"sqlBase64\":\"$SQL_B64\",\"maxRows\":200}"
```

### Oracle 连接与查询

选择 `Oracle` 后，页面默认端口为 `1521`，“服务名 / SID”通常填写服务名（例如 `orclpdb1` 或 `orcl.example.com`）；使用 SID 时填写 `SID:ORCL`。服务名和 SID 仅支持字母、数字、下划线、点、`$`、`#` 和连字符。接口沿用 `database` 字段：

```json
{
  "connectionId": "oracle-orders",
  "name": "Oracle 订单只读库",
  "type": "ORACLE",
  "host": "192.168.10.30",
  "database": "orclpdb1",
  "username": "APP_READER",
  "password": "your-password"
}
```

服务已包含 Oracle JDBC Thin 驱动，支持服务名和 SID 连接，无需安装 Oracle 客户端。连接格式依据 [Oracle JDBC 文档](https://docs.oracle.com/en/database/oracle/oracle-database/21/jajdb/oracle/jdbc/OracleDriver.html)。

Oracle 连接测试和默认查询使用 `SELECT 1 FROM DUAL`，每次操作先执行 `SET TRANSACTION READ ONLY`，结束后回滚并关闭连接。表列表显示账号可访问的业务 Schema 中的表和视图，过滤常见系统 Schema；若只读账号通过授权访问其他用户的表，可直接点击表名，或查询 `SELECT * FROM "APP_OWNER"."ORDERS"`。支持 `V$SESSION` 等 Oracle 标识符（需数据库授权），提交 SQL 末尾的单个分号会移除后再交给 JDBC 执行。

复杂 Oracle 查询可使用 `DECODE`、`NVL`、`date'2026-10-01'`、`START WITH / CONNECT BY`、`PIVOT / UNPIVOT`、`LISTAGG ... WITHIN GROUP`、`GROUPING SETS`、旧式外连接 `(+)`、Flashback 与分页。通过校验后保留原 SQL、Hint 和注释，只移除 JDBC 不需要的末尾分号，不重写查询逻辑。重复列名按原顺序分别显示，不会互相覆盖。含关联子查询、逗号连接混用 LEFT JOIN 的完整保单查询已有脱敏回归用例。

实际执行仍取决于数据库版本、表字段和账号权限。未写 Schema 的表按当前账号解析；`ORA-00942`、`ORA-00904`、`ORA-01427` 等错误会给出对应提示。SQL 解析基于 [Druid SQL Parser](https://github.com/alibaba/druid/wiki/SQL-Parser)，仅用于结构校验。

---

## 七、Quick-Deploy 自更新（本机部署自己）

用 Quick-Deploy 编译并发布 **它自己**：源码上传 → 本机 Maven 打包 → 产物落到本机 `releases/{buildId}/` → 交接脚本停旧起新。服务端零改动，靠「LOCAL 节点 + `customRestartCommand` + 交接脚本」实现，脚本与示例配置在 [`self-update/`](self-update/)。

### 1. 为什么不能用默认托管模式

默认托管模式会先停旧进程再起新进程，部署自己时这两步都会出事：

- 停机脚本的自保护只排除 `$$` 与 `$PPID`，而 Quick-Deploy 的 JVM 是脚本的祖父进程，会被直接杀掉，本次部署的 HTTP 响应也发不回来；
- 老进程没退干净就起新的，`--server.port` 绑定失败，新进程秒退，服务彻底下线。

配了 `customRestartCommand` 后服务端**不再执行内置停旧/起新**，只跑你的命令，因此把「停旧起新」交给一个脱离进程树的交接脚本即可。

### 2. 部署步骤

```bash
mkdir -p /opt/apps/quick-deploy/logs
cp target/quick-deploy-1.0.0.jar /opt/apps/quick-deploy/
cp self-update/handover.sh /opt/apps/quick-deploy/
```

注册项目（完整示例见 [`self-update/project-config.example.json`](self-update/project-config.example.json)，把 `remoteDeployDir` 换成实际目录；内网离线编译机把 `offlineBuild` 设为 `true` 并确保本地 Maven 仓库已就绪）：

```bash
curl -X POST http://127.0.0.1:9090/api/projects -H "Content-Type: application/json" -H "X-Deploy-Token: your-token" -d @self-update/project-config.example.json
```

之后每次自更新就是普通发布，源码 zip 里放 `pom.xml` 与 `src/`：

```bash
curl -X POST http://127.0.0.1:9090/api/projects/quick-deploy/pipeline -H "X-Deploy-Token: your-token" -F "file=@quick-deploy-src.zip"
```

接口会在几秒内返回（此时还是旧进程），随后交接脚本停旧起新。观察进度：

```bash
tail -f /opt/apps/quick-deploy/logs/self-update.log
```

`run/self-update.last` 记录结果：`OK|构建号|新PID|时间`、`ROLLED_BACK|回滚到的构建号|PID|时间` 或 `FAILED_*`。

### 3. 关键约束

- **`customRestartCommand` 外层的 `( ... & )` 不能省**。服务端拼的是 `cd '{deployDir}' && {你的命令}`，若命令直接以 `&` 结尾，整个 `cd && setsid ...` AND 列表会被一起后台化，那个子 shell 仍持有服务端的 stdout 管道并等待交接结束，本次部署的 HTTP 响应就发不回来（随后进程被交接脚本停掉，客户端只看到连接中断）。写成 `( setsid nohup bash handover.sh </dev/null >> log 2>&1 & )` 或 `{ ... & }` 才会立刻返回。
- **必须 `setsid` 脱离进程树**。若 Quick-Deploy 由 systemd 托管，默认 `KillMode=control-group` 会连带杀掉同一 cgroup 里的子进程，`setsid` 不足以逃逸；改用 `systemd-run --on-active=3s --unit=qd-self-restart systemctl restart quick-deploy`，或把 unit 设为 `KillMode=process`。
- **新实例沿用旧进程的真实启动参数**（JVM 参数、`--server.port`、`--quick-deploy.*` 等从旧进程命令行读取），所以端口、workspace、token 不会因为自更新而丢失；项目里的 `jvmOpts` / `appArgs` 在自定义命令模式下不参与启动，需要固定覆盖时写 `self-update.env`。
- **回滚版本取自旧进程命令行，不是 `current.build`**：自定义命令模式下服务端在命令返回后立刻把 `current.build` 写成了新构建号，此刻它已经不代表正在运行的版本。
- 首次接管时服务可能是手工 `java -jar` 起的、没有 `run/app.pid`，脚本会按部署目录反查 java 进程（只认 java 可执行文件，不会误伤命令行里提到该目录的 shell）。

### 4. 可选覆盖

在 `{remoteDeployDir}/self-update.env` 里写 shell 变量即可覆盖默认值：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `JAVA_BIN` | `java` | java 可执行文件路径 |
| `JVM_OPTS` / `APP_ARGS` | 沿用旧进程 | 固定覆盖启动参数 |
| `SERVER_PORT` | 从 `APP_ARGS` 解析，退回 `9090` | 健康探测端口 |
| `HANDOVER_DELAY` | `3` | 停旧前等待秒数，留给 HTTP 响应返回 |
| `STOP_TIMEOUT` | `20` | 优雅停机等待秒数，超时 `kill -9` |
| `HEALTH_TIMEOUT` | `60` | 新实例健康探测最长秒数，超时即回滚 |

健康探测不依赖 actuator：只要端口能回 HTTP 状态码（200/401 皆算）就视为就绪。新版本起不来或探测超时会自动回滚到上一个版本并写回 `current.build`；连回滚都失败时日志标记 `[FATAL]`，需要人工介入。

### 5. 本机节点的状态与停机语义

状态/停机脚本原本会排除父进程（`$PPID`），用于避免误伤 SSH 侧的包装进程。但本机节点的父进程就是 Quick-Deploy 自己，自更新场景下被监控的应用正是它，排除会导致 `/status` 误判为 `STOPPED` 并退化到 `ps` 兜底扫描。现在 **`nodeType = LOCAL` 时不再排除父进程**（`$$` 自身排除保留），远程 SSH 节点行为不变：

- `/status` 能正确报出自身 PID、运行时长与启动命令行；
- 相应地，对本机节点调用 `/stop`（未配 `customStopCommand`）现在会真的停掉 Quick-Deploy 自己，HTTP 响应会随进程退出而中断——这是预期行为，需要重启请走自更新或外部守护。此时停机脚本自身也会随进程一起被中断，`run/app.pid` 可能残留失效内容，不影响后续状态判断（脚本会先校验 PID 是否存活）。

残留限制：`run/app.pid` 缺失或失效时仍会走 `ps` 兜底扫描，它按 `{deployDir}/releases/` 匹配命令行，理论上可能命中命令行里恰好提到该路径的其他 shell。正常自更新流程会写好 `app.pid`，不会走到兜底；判断实际运行版本也可以直接看 `run/app.pid`、`run/current.build` 与 `run/self-update.last`。
