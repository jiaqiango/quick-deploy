# Quick-Deploy (内网源码上传、本地编译与 SFTP/SSH 远程部署服务)

## 控制台加密 API（支持 HTTP / HTTPS，不校验 SSL 证书）

控制台的远程部署、数据库执行、Git 摆渡和插件管理统一通过应用层加密报文访问，同时支持 HTTP 与 HTTPS 入口；客户端不校验 SSL 证书或域名，始终对请求与响应做应用层加解密。业务方法、路径、查询参数、令牌和文件名随请求密文发送，请求体、上传文件和响应均校验完整性。

使用 Nginx 反向代理时（无论对外提供 HTTP 还是 HTTPS），控制台宿主默认通过 HTTP `9090` 端口接收转发。同机部署时可将 `server.address` 设为 `127.0.0.1`。节点守护进程托管宿主时，Nginx 转发到守护进程的 `entryPort`。

以下示例配置按同机、根路径转发。`client_max_body_size` 给 500 MiB 的上传保留加密报文开销。

```nginx
location ^~ /internal/self-update/ {
    return 404;
}

location / {
    proxy_pass http://127.0.0.1:9090;
    client_max_body_size 501m;
}
```

以下命令使用发行包中的加密客户端，需要 Java 17 或更新版本。`QUICK_DEPLOY_BASE_URL` 可填写 HTTP 或 HTTPS 地址（自签名 HTTPS 证书也会跳过校验）。

```bash
export QUICK_DEPLOY_BASE_URL='http://127.0.0.1:9090'
export QUICK_DEPLOY_API_CLIENT='/opt/apps/quick-deploy/quick-deploy-api-client.jar'
# 服务端配置访问令牌时，通过环境变量 QUICK_DEPLOY_API_TOKEN 提供
# 管理插件时，通过 QUICK_DEPLOY_PLUGIN_ADMIN_TOKEN 提供独立管理员令牌
qd() { java -jar "$QUICK_DEPLOY_API_CLIENT" "$@"; }
qd --method GET --path /api/projects
```

使用发行包中的 `scripts/quick-deploy.ps1` 时，可通过 `-ApiClientJar` 或 `QUICK_DEPLOY_API_CLIENT` 指定客户端。Git 摆渡配置 `uploadUrl` 时支持 HTTP 或 HTTPS，并设置 `apiClientJar` 或 `QUICK_DEPLOY_API_CLIENT`。需要保存响应文件时给 CLI 传入 `--output FILE`。

切换宿主时同步更新调用脚本和客户端 JAR，并重新加载已打开的控制台页面。

应用层入口为 `POST /api/secure/exchange`。公钥从 `GET /api/secure/key` 获取，随宿主重启更新。请求以 4 字节大端长度和 JWE 紧凑报文开头，随后按 RFC 8188 加密请求体。JWE 使用 RSA-OAEP-256 与 A256GCM，并携带独立的请求和响应记录密钥。响应中的逻辑 HTTP 状态和媒体类型也包含在密文中。宿主拒绝重复请求号、超出 120 秒时间窗口的报文以及无效或截断的密文。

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

发行目录包含 `quick-deploy-console.jar`、`quick-deploy-api-client.jar`、`start.sh`、三个业务插件的初始版本包（`bootstrap-plugins/`）和节点守护进程（`plugins/quick-deploy-remote-plugin.jar`）。宿主先启动固定入口，再加载业务插件。根目录 `mvn package` 构建宿主和业务插件。完整发行包由 `package-dist.sh` 打包。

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
    "appArgs": "--spring.profiles.active=prod",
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
qd --method POST --path "/api/projects/order-service/plugin/install"
qd --method GET --path "/api/projects/order-service/plugin/status"

# 发起部署，调用保持同步；目标机任务独立于 SSH 请求执行
qd --method POST --path "/api/projects/order-service/deploy" \
  --json '{}'

# 请求或 SSH 断开后，通过记录中的部署编号核验结果，避免重复提交
qd --method GET --path "/api/projects/order-service/deployments"
qd --method GET --path "/api/projects/order-service/deployments/DEPLOYMENT_ID"
```

历史配置缺省为 `RESTART`，继续采用下文原有重启流程；不会因为升级控制台自动改变线上入口。插件模式不执行原有 `customRestartCommand` / `customStopCommand`。插件自身升级、WebSocket/无限长连接和主机故障高可用不属于本轮不停机保证，普通 HTTP 和网页发布是验收范围。

---

针对**网络受限/内网隔离环境**设计的轻量级 Java 持续构建与远程部署服务：
1. **接口上传源码**：通过 REST API 上传 `.zip` 源码包至编译服务器。
2. **编译机本地打包**：在编译机调用 Maven / Gradle（支持内网 `settings.xml` 与 `-o` 离线构建）生成可执行 JAR/WAR 并归档。
3. **SFTP 分发 + SSH 远程重启**：通过 **SFTP** 将编译产物上传到一台或多台目标服务器，并通过 **SSH** 在远程服务器上完成优雅停机、启动新进程、存活检查及远程日志查看。

---

## 一、核心架构与特性

```mermaid
flowchart LR
    A["加密 API 客户端"] -->|1. 上传源码 ZIP| B["Quick-Deploy 编译部署服务"]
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

## 三、加密 API 调用示例

### 1. 注册项目及部署目标节点配置 (`POST /api/projects`)

```bash
qd --method POST --path "/api/projects" \
  --json '{
    "projectId": "order-service",
    "name": "订单核心服务",
    "buildTool": "MAVEN",
    "buildArgs": "clean package -DskipTests",
    "offlineBuild": false,
    "mavenSettingsPath": "/opt/maven/conf/settings-intranet.xml",
    "jvmOpts": "-Xms512m -Xmx1024m -XX:+UseG1GC",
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
        "appArgs": "--spring.profiles.active=prod --server.port=8081",
        "customRestartCommand": ""
      }
    ]
  }'
```
> 若使用 SSH 免密私钥登录，可将 `"authType"` 设为 `"PRIVATE_KEY"`，并填写 `"privateKeyPath": "/root/.ssh/id_rsa"`。

在 `remoteServers[].appArgs` 中填写每个节点的应用启动参数。省略该字段或设为 `null` 时继承旧的项目级 `appArgs`，设为 `""` 时使用空参数。部署请求中的非空 `customAppArgs` 会临时覆盖本次选中的节点。使用自定义重启命令的节点可以通过 `APP_ARGS` 环境变量读取已配置的节点参数。

#### 本地节点部署 (`nodeType: "LOCAL"`)

部署位置也可以直接选本机：产物不走 SFTP 而是复制到本机目录，启停脚本由本机 bash 执行，**不需要 host / 用户名 / 密码 / 私钥**，适合本机没有 sshd 或不想为 localhost 维护凭据的场景。

```bash
qd --method POST --path "/api/projects" \
  --json '{
    "projectId": "local-demo",
    "name": "本机演示服务",
    "buildTool": "MAVEN",
    "jvmOpts": "-Xms256m -Xmx512m",
    "remoteServers": [
      {
        "serverId": "local-1",
        "nodeType": "LOCAL",
        "remoteDeployDir": "/opt/apps/local-demo",
        "remoteJavaBin": "/usr/local/jdk17/bin/java",
        "appArgs": "--server.port=8081"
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
qd --method POST --path "/api/projects/order-service/upload?version=v1.0.1" \
  --upload "./order-service-src.zip"
```

#### (2) 编译源码 (`POST /api/projects/{projectId}/build`)
```bash
# autoDeploy=true 时编译成功后自动触发 SFTP 上传 + SSH 重启；设为 false 则仅编译归档
qd --method POST --path "/api/projects/order-service/build" \
  --json '{
    "async": false,
    "autoDeploy": false
  }'
```

#### (3) SFTP 上传并 SSH 远程重启部署 (`POST /api/projects/{projectId}/deploy`)
```bash
# 默认将最新一次成功的构建产物通过 SFTP 上传至所有远程节点并 SSH 重启
qd --method POST --path "/api/projects/order-service/deploy" \
  --json '{}'

# 指定历史 buildId 一键回滚到指定节点 (可选 serverId)
qd --method POST --path "/api/projects/order-service/deploy" \
  --json '{
    "buildId": "b20261026_153000_001",
    "serverId": "node-1"
  }'
```

### 3. 一键全链路接口：上传源码 + 编译 + SFTP上传 + SSH重启 (`POST /api/projects/{projectId}/pipeline`)

```bash
qd --method POST --path "/api/projects/order-service/pipeline?version=v1.0.2" \
  --upload "./order-service-src.zip"
```

### 4. SSH 远程状态检查、远程日志查看与远程启停

```bash
# 通过 SSH 检查所有目标服务器上的进程存活状态、远程 PID、运行时长及启动命令
qd --method GET --path "/api/projects/order-service/status"

# 通过 SSH 实时拉取远程服务器上的应用日志末尾 200 行 (可指定 serverId)
qd --method GET --path "/api/projects/order-service/logs?serverId=node-1&lines=200"

# 通过 SSH 远程重启应用
qd --method POST --path "/api/projects/order-service/restart?serverId=node-1"

# 通过 SSH 远程停止应用
qd --method POST --path "/api/projects/order-service/stop?serverId=node-1"

# 在编译机本机（默认项目源码目录）或指定节点执行 Shell 命令（如手动编译）
qd --method POST --path "/api/projects/order-service/shell" \
  --json '{"targetType":"BUILD_HOST","command":"mvn clean package -DskipTests","timeoutSeconds":300}'
```

---

## 四、前端编译产物 (`STATIC` dist.zip) 推送与部署

当项目类型 `buildTool` 配置为 `"STATIC"` 时，系统支持直接上传前端编译好的静态包（如 `dist.zip`），无需本地编译，将产物投放到目标节点并自动解压覆盖站点目录（支持自动剥离外层单目录 `dist/`，并兼容 `unzip` / `python3` / `python` / `jar` 解压及历史版本一键回滚）。目标节点同样支持 `nodeType: "LOCAL"` 本机部署，例如把 `remoteDeployDir` 指向本机的 Nginx 站点目录。

### 1. 注册前端静态项目 (`POST /api/projects`)
```bash
qd --method POST --path "/api/projects" \
  --json '{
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
qd --method POST --path "/api/projects/demo-web/pipeline?version=v1.0.0" \
  --upload "./dist.zip"
```

### 3. 前端版本一键回滚 (`POST /api/projects/{projectId}/deploy`)
```bash
qd --method POST --path "/api/projects/demo-web/deploy" \
  --json '{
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

- **外网导出脚本**（离线导出使用 Python 3 与 `git`，HTTP 上传使用加密客户端）：位于 `git-sync/git_bundle_exporter.py`（配置示例 `git-sync/exporter-config.example.json`），支持 `export`、`watch`（持续轮询）与 `status`。
- **内网双命名空间增量改写**：
  - 历史已同步的 Commit SHA 通过 `workspaces/git-mirrors/{mirrorId}/sha-map.tsv` 持久化固定，后续增量同步天然保持 fast-forward 推送，不反复重写全库历史；
  - 支持精确映射（`exactEmailMap`，可同时修正姓名）、域名替换（`domainMap`）、兜底策略（`REPLACE_DOMAIN` / `FIXED` / `KEEP`），以及可选 Commit Message Trailer 替换（`rewriteTrailers`），并自动剥离改写后失效的 PGP 签名。
  - 若单独在无 JDK 的内网机运行，也可直接使用独立内网脚本 `git-sync/git_bundle_importer.py`（配置示例 `git-sync/importer-config.example.json`）。

### 1. 注册内网 Git 镜像及邮箱替换规则 (`POST /api/git-mirrors`)
```bash
qd --method POST --path "/api/git-mirrors" \
  --json '{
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

# 持续守护轮询导出（可配置 uploadUrl 与 apiClientJar 直接推送加密接口，或输出到摆渡目录）
python3 git-sync/git_bundle_exporter.py --config git-sync/exporter-config.example.json watch --interval 60
```

### 3. 内网收包、状态查询与邮箱规则重放
- **目录摆渡自动导入**：将外网生成的 `sync-*.zip` 放入 `workspaces/git-mirrors/{mirrorId}/inbox/`（或自定义 `inboxDir`），`quick-deploy` 定时任务按 `seq` 顺序自动导入改写并推送。
- **HTTP 手动/接口上传导入**：
  ```bash
  qd --method POST --path "/api/git-mirrors/order-service/import" \
    --upload "./sync-000001-full.zip"
  ```
- **手动触发扫描 / 修改邮箱规则后全量重放 / 查看记录与日志**：
  ```bash
  qd --method POST --path "/api/git-mirrors/order-service/scan-inbox"
  qd --method POST --path "/api/git-mirrors/order-service/rebuild"
  qd --method GET --path "/api/git-mirrors/order-service/records"
  qd --method GET --path "/api/git-mirrors/order-service/logs?lines=200"
  ```

---

## 六、Web 数据库连接与 SQL 执行

启动服务后访问控制台入口下的 `/databases.html`，或点击顶部导航中的“数据库执行”。

1. 点击“新增”，填写连接 ID、名称、类型（MySQL / PostgreSQL / Oracle）、主机、端口、数据库名（Oracle 填服务名或 SID）及账号密码。数据库必须能从 Quick-Deploy 服务端访问。
2. 点击“测试连接”确认配置；测试不会保存配置。点击“保存”后，连接会在服务重启后保留。
3. 左侧列出可访问的用户表和视图，支持按表名或 Schema 筛选。点击表名即可预览数据。
4. 在 SQL 编辑框中输入一条语句，点击“执行 SQL”或按 `Ctrl / ⌘ + Enter`。查询结果显示列名、数据、返回行数和耗时，空值显示为 `NULL`。修改结果显示影响行数和耗时，返回数据的修改语句会显示结果表。
5. 点击结果区的“复制 JSON”即可复制当前执行结果。`columns` 与 `rows` 按列位置对应，保留同名列和 `null`。修改结果的影响行数见 `affectedRows`，返回数据的截断状态见 `truncated`。

服务按所选数据库方言解析单条 SQL。查询支持多表 JOIN、关联子查询、多层 CTE、UNION、CASE、聚合与窗口函数，使用只读事务，执行结束后回滚。数据修改支持 `INSERT`、`UPDATE`、`DELETE`，以及相应方言支持的 `MERGE` 和 MySQL `REPLACE`。写入使用连接账号的权限，事务性修改成功后提交，执行出错时回滚。

支持 Oracle `/*+ ... */` Hint、`--(...)` 无空格行注释、`q'[...]'` 替代引号，以及 PostgreSQL 美元引号和 `E'...'` 字符串。MySQL 行注释 `--` 后需有空白，字符串转义请使用成对引号或 `CHAR()`。SQL 最大 50000 字符，括号嵌套最多 128 层。DDL、多语句、MySQL 执行型注释及会话变量会在校验阶段被拒绝。

连接超时为 10 秒，语句执行和网络读超时为 30 秒。结果表默认显示 200 行，可调整为 1–1000 行。最多返回 200 列，每个字段展示约 4000 字符，结果总字符数约 200 万，达到上限时页面提示截断。二进制字段显示为 Base64。表列表最多支持 5000 项，更多表可通过 SQL 筛选系统目录。

连接配置存储在 `{quick-deploy.workspace-root}/.database-connections/connections.json`，密码以明文保存在服务端文件中，支持 POSIX 权限的平台会将目录设为 `0700`、文件设为 `0600`。接口不返回密码；编辑时省略 `password` 保留原密码，传入空字符串则清空。页面提供“清空已保存的密码”选项。删除连接只删除本地配置。

配置 `quick-deploy.api-token` 后，接口使用 `X-Deploy-Token` 校验。控制台用户通过同一连接执行 SQL 时，共用该连接所配置账号的数据库权限。

解密后的执行请求使用 `sqlBase64` 字段，内容为 SQL 原文的 UTF-8 Base64 编码。服务端解码并校验后执行，逻辑字段缺失或编码非法时返回 400。修改语句的结果字段 `affectedRows` 表示 JDBC 返回的影响行数，未提供计数时为 `-1`。返回数据的语句以结果表响应。

| 方法 | 路径 | 功能 |
| --- | --- | --- |
| GET | `/api/databases` | 查询连接配置，隐藏密码 |
| POST | `/api/databases` | 新增或更新连接 |
| DELETE | `/api/databases/{id}` | 删除连接配置 |
| POST | `/api/databases/test` | 测试提交的连接配置，不保存 |
| GET | `/api/databases/{id}/tables` | 查询用户表和视图 |
| POST | `/api/databases/{id}/query` | 执行单条查询或数据修改语句，SQL 以 `sqlBase64` 传输 |

保存连接的请求示例（不传 `port` 时使用 MySQL `3306` / PostgreSQL `5432` / Oracle `1521`）：

```json
{
  "connectionId": "order-db",
  "name": "订单开发库",
  "type": "MYSQL",
  "host": "192.168.10.20",
  "port": 3306,
  "database": "orders",
  "username": "orders_dev",
  "password": "your-password"
}
```

执行 SQL 时，CLI 会加密包含 `sqlBase64` 的逻辑请求体。

```bash
SQL_B64=$(printf '%s' "SELECT id, status FROM orders WHERE status = 'PAID'" | base64 -w 0)
qd --method POST --path "/api/databases/order-db/query" \
  --json "{\"sqlBase64\":\"$SQL_B64\",\"maxRows\":200}"
```

### Oracle 连接与执行

选择 `Oracle` 后，页面默认端口为 `1521`，“服务名 / SID”通常填写服务名（例如 `orclpdb1` 或 `orcl.example.com`）；使用 SID 时填写 `SID:ORCL`。服务名和 SID 仅支持字母、数字、下划线、点、`$`、`#` 和连字符。接口沿用 `database` 字段：

```json
{
  "connectionId": "oracle-orders",
  "name": "Oracle 订单开发库",
  "type": "ORACLE",
  "host": "192.168.10.30",
  "database": "orclpdb1",
  "username": "APP_DEVELOPER",
  "password": "your-password"
}
```

服务已包含 Oracle JDBC Thin 驱动，支持服务名和 SID 连接，无需安装 Oracle 客户端。连接格式依据 [Oracle JDBC 文档](https://docs.oracle.com/en/database/oracle/oracle-database/21/jajdb/oracle/jdbc/OracleDriver.html)。

Oracle 连接测试和默认查询使用 `SELECT 1 FROM DUAL`。连接测试、表浏览和查询在 `SET TRANSACTION READ ONLY` 事务中运行。表列表显示账号可访问的业务 Schema 中的表和视图，过滤常见系统 Schema。可点击表名预览，跨 Schema 查询可使用 `SELECT * FROM "APP_OWNER"."ORDERS"`。支持 `V$SESSION` 等 Oracle 标识符（需数据库授权），SQL 末尾的单个分号会移除后再交给 JDBC 执行。

复杂 Oracle 查询可使用 `DECODE`、`NVL`、`date'2026-10-01'`、`START WITH / CONNECT BY`、`PIVOT / UNPIVOT`、`LISTAGG ... WITHIN GROUP`、`GROUPING SETS`、旧式外连接 `(+)`、Flashback 与分页。通过校验后保留原 SQL、Hint 和注释，只移除 JDBC 不需要的末尾分号，不重写查询逻辑。重复列名按原顺序分别显示，不会互相覆盖。含关联子查询、逗号连接混用 LEFT JOIN 的完整保单查询已有脱敏回归用例。

实际执行仍取决于数据库版本、表字段和账号权限。未写 Schema 的表按当前账号解析；`ORA-00942`、`ORA-00904`、`ORA-01427` 等错误会给出对应提示。SQL 解析基于 [Druid SQL Parser](https://github.com/alibaba/druid/wiki/SQL-Parser)，仅用于结构校验。

---

## 七、控制台业务插件热更

控制台宿主负责固定入口、鉴权、导航与插件管理。远程部署、数据库执行和 Git 摆渡分别运行在同一 JVM 内的独立 Spring MVC 上下文中。部署节点上的 `remote-plugin` 继续通过 SSH/SFTP 管理目标应用的发布与切流。宿主可以在业务插件目录为空时启动。

| 插件 ID | 页面 | 现有 API |
| --- | --- | --- |
| `deploy` | `/projects.html`、`/project.html`、`/project-edit.html` | `/api/projects` |
| `database` | `/databases.html` | `/api/databases` |
| `git-mirror` | `/git-mirrors.html` | `/api/git-mirrors` |
| `files` | `/files.html` | `/api/files` |

### 构建、启用和回滚

```bash
mvn -pl database-plugin -am -Dplugin.version=1.0.1 package
```

上传 `database-plugin/target/database-plugin-bundle.zip`。其他插件对应 `deploy-plugin`、`git-mirror-plugin` 和 `files-plugin` 模块，包内的 `plugin.json` 声明版本。使用新版本号发布有变化的内容。活动指针和历史版本存储在 `quick-deploy.console-plugins-dir`（默认 `./console-plugins`）。初装时宿主从 `quick-deploy.console-plugin-seed-dir`（默认 `./bootstrap-plugins`）加载尚未启用的发行版。

在宿主配置中设置独立的 `quick-deploy.plugin-admin-token`，打开 `/plugins.html`，上传可信的内部版本包，再选择该版本启用。选择已安装的旧版本即可回滚。业务请求继续使用原有的 `X-Deploy-Token`。管理 API 的写操作还需要 `X-Plugin-Admin-Token`，管理员令牌留空时管理 API 仅供查看。

- `GET /api/console/plugins` 查询活动版本、已安装版本和操作进度。
- `POST /api/console/plugins/{id}/versions` 上传 multipart 字段 `file`。相同版本和内容可以重复提交。
- `POST /api/console/plugins/{id}/activate` 提交 `{"version":"1.0.1"}`。HTTP 202 表示任务已受理，最终结果以查询状态为准。

候选版本通过装载和接口校验后，宿主在旧版的 HTTP 请求、排队构建、运行中的构建和定时任务全部完成时切换。期间活动旧版继续服务，管理页显示“等待旧版空闲”。候选装载失败时保留原活动版本。各版本的页面资源按版本号访问。Spring、JDBC 驱动和 JGit 属于固定运行库，随宿主在维护窗口升级。

### 从旧一体控制台迁移

首次迁移需要维护窗口。暂停新的发布和导入，等旧控制台请求与后台任务结束。保留原有 `workspaces`、远程节点归档、原 JAR 和启动配置。新宿主继续使用原绝对工作区和 `quick-deploy.api-token`，业务数据仍按原格式读取。标记了 `consoleSelfUpdate: true` 的旧项目在远程部署插件中保留历史记录。

- **旧控制台直接监听端口**。按原启动方式停止旧进程，确认端口已释放后，以同一用户和原参数执行新发行目录的 `bash start.sh start`。若 `start.env` 显式指定了旧 `JAR`，将其指向 `quick-deploy-console.jar`。
- **旧入口由节点守护进程监听**。保留该守护进程和原项目键。用它的 `ctl` 对旧控制台项目单独执行 `{"action":"stop","projectKey":"<原项目键>"}`，确认旧实例已排空，状态为 `STOPPED`。原项目键可从插件目录下 `projects/` 的相应项目文件名取得。然后用原引导配置和新宿主 JAR 接入已有入口：

```bash
bash self-update/start-console.sh /绝对路径/原引导配置.json /绝对路径/quick-deploy-console.jar
```

引导配置须沿用原项目 ID、部署目录、入口端口和插件目录，以复用同一个监听入口。配置仅供节点守护进程启动宿主。若发行文件放在另一个目录，请在引导配置的 `appArgs` 中指定 `quick-deploy.console-plugin-seed-dir` 和 `quick-deploy.console-plugins-dir` 的绝对路径，并保留原工作区参数。

---

## 八、文件上传与下载 (`files-plugin`)

启动服务后访问控制台入口下的 `/files.html`，或点击顶部导航中的“文件传输”。

- **受控根目录**：默认使用 `{quick-deploy.workspace-root}/.file-transfer/files`，可通过 `quick-deploy.file-transfer-root` 指定主机上的任意受控目录（不允许设为 `/` 或符号链接）。所有路径操作均校验相对路径并拒绝路径穿越与符号链接访问。
- **Web 控制台能力**：支持逐级进入子目录、面包屑与返回上级、按名称筛选、拖拽或点击上传任意格式文件（显示加密、上传与保存进度，支持同名覆盖确认）、加密下载以及删除文件或空目录（非空目录会被拒绝以防止误删）。
- **单文件上限**：沿用应用层加密通道的 `500 MiB` 上限（可通过 `quick-deploy.file-transfer-max-bytes` 下调）。

| 方法 | 路径 | 参数 | 功能 |
| --- | --- | --- | --- |
| GET | `/api/files` | `path`（可选，默认根目录） | 浏览目录与文件列表 |
| POST | `/api/files/upload` | `path`（可选）、`overwrite`（可选，默认 `false`）、文件字段 `file` | 上传文件到指定目录 |
| GET | `/api/files/download` | `path`（必填） | 下载指定文件 |
| DELETE | `/api/files` | `path`（必填） | 删除文件或空目录 |

```bash
# 查看根目录文件
qd --method GET --path "/api/files"

# 上传任意文件到子目录 releases（同名覆盖时添加 &overwrite=true）
qd --method POST --path "/api/files/upload?path=releases" --upload "./app.tar.gz"

# 下载文件到本地
qd --method GET --path "/api/files/download?path=releases/app.tar.gz" --output "./app.tar.gz"

# 删除文件或空目录
qd --method DELETE --path "/api/files?path=releases/app.tar.gz"
```
