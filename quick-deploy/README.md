# Quick-Deploy (内网源码上传、本地编译与 SFTP/SSH 远程部署服务)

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
   - 一个项目可配置 1 台或多台远程目标服务器，发布时自动通过 SFTP 同步产物并通过 SSH 滚动重启，也可指定 `serverId` 只操作某一台节点。
3. **两种远程重启策略（自动托管 / 自定义脚本）**：
   - **默认内置托管模式**（无需在目标服务器编写任何脚本）：通过 SSH 自动管理远程 `{remoteDeployDir}/run/app.pid`，先执行 `kill -15` 优雅停机并等待，超时后 `kill -9`，随后执行 `nohup java [jvmOpts] -jar ... >> app.log 2>&1 &` 后台启动，并等待 `startupVerifySeconds` 校验远程 PID 存活（若启动秒退则自动通过 SSH 抓取远程 `app.log` 末尾报错返回给接口调用方）。
   - **自定义重启脚本模式**（配置 `customRestartCommand`）：SFTP 上传完成后，自动更新软链接 `{remoteDeployDir}/{jarName}` 指向最新构建版本，并通过 SSH 执行用户指定的重启命令（如 `systemctl restart order-service` 或 `sh /opt/apps/order/restart.sh`）。
4. **不可变版本归档与远程一键回滚**：
   - 编译机与远程服务器均按 `releases/{buildId}/` 隔离存放每次构建的 JAR 包，调用 `/deploy` 接口传入历史 `buildId` 即可一键回滚。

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

### 2. 远程目标部署服务器目录 (`{remoteDeployDir}`)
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

### 1. 注册项目及远程 SSH/SFTP 服务器配置 (`POST /api/projects`)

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

## 四、前端编译产物 (`STATIC` dist.zip) 推送与远程部署

当项目类型 `buildTool` 配置为 `"STATIC"` 时，系统支持直接上传前端编译好的静态包（如 `dist.zip`），无需本地编译，通过 SFTP 推送至远程服务器并通过 SSH 自动解压覆盖站点目录（支持自动剥离外层单目录 `dist/`，并兼容 `unzip` / `python3` / `python` / `jar` 解压及历史版本一键回滚）。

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
