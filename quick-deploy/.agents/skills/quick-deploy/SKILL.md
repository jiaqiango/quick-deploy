---
name: quick-deploy
description: >-
  通过 Quick-Deploy 服务接口完成内网源码打包上传、编译机本地 Maven/Gradle 构建、前端 STATIC 编译产物 (dist.zip) 归档、SFTP 产物分发及 SSH 远程部署与运维管控。
  当用户需要将本地项目（如 policy-center-parent 各微服务模块或 policy-center-frontend 前端编译产物 policy-web）推送到编译部署服务、触发远程编译打包、一键流水线发布 (pipeline)、按构建号回滚、查看远程节点运行状态或拉取远程应用日志时使用此技能。
---

# Quick-Deploy 接口推送与远程部署技能

本技能用于指导智能体将本地 Java（Maven / Gradle）项目源码（如 `policy-center-parent` 下的 `policy-gateway`、`policy-query`、`policy-ingest`、`policy-admin` 等可运行服务模块）打包并通过 REST API 推送至 **Quick-Deploy 编译部署服务**，自动完成编译机本地打包、SFTP 分发至一台或多台目标服务器、SSH 远程优雅重启、版本回滚及运行状态/日志核验。

---

## 核心工作流概览

```mermaid
flowchart TD
    A["阶段一: 检查/注册项目与远程 SSH 节点配置<br/>GET / POST /api/projects"] --> B["阶段二: 本地源码净室打包 (.zip)<br/>排除 .git / target / build / .idea / node_modules"]
    B --> C{"阶段三: 选择推送与部署模式"}
    C -->|"模式 A: 一键全链路发布 (推荐)"| D["POST /api/projects/{projectId}/pipeline<br/>上传 ZIP -> 同步编译 -> SFTP 上传 -> SSH 重启"]
    C -->|"模式 B: 分步可控构建与发布"| E["1. POST /{projectId}/upload<br/>2. POST /{projectId}/build<br/>3. POST /{projectId}/deploy"]
    C -->|"模式 C: 历史版本一键回滚"| F["POST /api/projects/{projectId}/deploy<br/>指定历史 buildId (+ 可选 serverId)"]
    D --> G["阶段四: 远程运行状态核验与日志排查<br/>GET /{projectId}/status & GET /{projectId}/logs"]
    E --> G
    F --> G
```

---

## 阶段一：环境连接与项目配置管理

- **默认服务根地址 (`BaseUrl`)**：`https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy`
- **接口路径前缀**：`${BaseUrl}/api/projects`（即 `https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects`）
- 若服务端配置了 `quick-deploy.api-token`，所有 `/api/**` 请求须携带请求头 `X-Deploy-Token: <token>`。

### 1. 查询已注册项目

```bash
# 查看所有项目列表
curl -k -s "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects"

# 查看指定项目详情（确认 remoteServers、buildArgs、subModulePath、latestBuildId 等）
curl -k -s "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin"
```

### 2. 注册或更新项目配置 (`POST /api/projects`)

首次部署项目或需调整构建参数/目标服务器时，调用 `POST /api/projects`。针对 `policy-center-parent` 多模块聚合工程，需将整个父工程源码打包上传，并通过 `subModulePath` 指定要构建与部署的子服务（如 `policy-gateway`、`policy-query`、`policy-ingest`、`policy-admin`）：

```bash
curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects" \
  -H "Content-Type: application/json" \
  -d '{
    "projectId": "policy-admin",
    "name": "保单中心-运营管理后台服务",
    "buildTool": "MAVEN",
    "buildArgs": "clean package -DskipTests",
    "offlineBuild": false,
    "mavenSettingsPath": "",
    "jdkHome": "",
    "subModulePath": "policy-admin",
    "artifactRelPath": "",
    "jvmOpts": "-Xms512m -Xmx1024m",
    "appArgs": "--spring.profiles.active=sit",
    "remoteServers": [
      {
        "serverId": "node-1",
        "host": "10.33.74.221",
        "port": 22,
        "username": "appuser",
        "authType": "PASSWORD",
        "password": "YourSshPassword",
        "remoteDeployDir": "/tpsys/applications/apps/policy-admin",
        "remoteJavaBin": "java",
        "customRestartCommand": "",
        "customStopCommand": ""
      }
    ]
  }'
```

> [!IMPORTANT]
> **关键配置要点**：
> - **`policy-center-parent` 多模块构建机制**：配置 `"subModulePath": "policy-admin"`（或 `policy-gateway`、`policy-query`、`policy-ingest`）后，编译机执行 Maven 时会自动追加 `-pl policy-admin -am` 连同依赖模块一并编译，并自动从 `policy-admin/target/` 下提取可执行 Spring Boot Fat JAR。
> - **部署位置 (`nodeType`)**：默认 `"SSH"`（远程服务器）；设为 `"LOCAL"` 则部署到 Quick-Deploy 服务所在本机，产物直接复制、脚本由本机 bash 执行，**无需 host / username / password / privateKeyPath**，`remoteDeployDir` 填本机绝对路径（不能是 `/`、`/etc`、`/usr` 等系统目录）。两种节点可在同一项目里混用。
> - **SSH 认证方式 (`authType`)**：`nodeType = "SSH"` 时支持 `"PASSWORD"`（填 `password`）或 `"PRIVATE_KEY"`（填编译机上的私钥路径 `privateKeyPath` 与可选 `privateKeyPassphrase`）。
> - **重启策略**：
>   - `customRestartCommand` **留空（默认托管模式）**：服务端自动管理 `{remoteDeployDir}/run/app.pid`，先 `kill -15` 优雅停机（超时后 `kill -9`），再执行 `nohup java [jvmOpts] -jar ... >> app.log 2>&1 &`，并等待 `startupVerifySeconds` 校验进程存活。
>   - `customRestartCommand` **非空（自定义脚本模式）**：产物投放后自动更新 `{remoteDeployDir}/{jarName}` 软链接，并注入环境变量 `DEPLOY_DIR`、`BUILD_ID`、`JAR_PATH` 执行自定义重启命令。

---

## 阶段二：本地源码净室打包 (`.zip`)

Quick-Deploy 仅接受 `.zip` 格式的源码包，且解压后根目录必须包含 `pom.xml`（Maven）或 `build.gradle` / `build.gradle.kts` / `settings.gradle`（Gradle）。服务端自带单层顶层目录自动剥离与 Zip-Slip 防护。

> [!TIP]
> **打包必须排除的目录与文件**：
> 严禁将本地 `.git/`、`target/`、`build/`、`node_modules/`、`.idea/`、`.vscode/`、`.agents/`、`logs/`、`*.zip` 打入源码包，否则会导致上传体积暴增（可能超过 500MB 限制）或污染编译机缓存。

推荐使用内置脚本 [`scripts/quick-deploy.ps1`](./scripts/quick-deploy.ps1) 自动执行净室压缩并推送。

---

## 阶段三：执行推送、编译与部署

### 快速方式：使用内置 PowerShell 自动化脚本（推荐）

脚本路径：[`scripts/quick-deploy.ps1`](./scripts/quick-deploy.ps1)（默认 `BaseUrl` 已配置为 `https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy`）

```powershell
# 0. 查询远程服务上已注册的所有项目列表
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action projects

# 1. 一键打包 policy-center-parent 源码并执行全链路发布 (upload -> build -> SFTP -> SSH restart)
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action pipeline `
  -ProjectId "policy-admin" `
  -SourceDir "d:\IdeaProjects\policy-center-parent" `
  -Version "v1.0.2"

# 2. 仅打包并上传源码
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action upload `
  -ProjectId "policy-admin" `
  -SourceDir "d:\IdeaProjects\policy-center-parent" `
  -Version "v1.0.2"

# 3. 触发编译（可设 -AutoDeploy $true 编译成功后自动部署）
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts/quick-deploy.ps1 `
  -Action build `
  -ProjectId "policy-admin"

# 4. 部署最新构建产物（或指定 -BuildId 回滚历史版本、指定 -ServerId 发布单节点）
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action deploy `
  -ProjectId "policy-admin" `
  -BuildId "b20261026_174740_972" `
  -ServerId "node-1"

# 5. 查看远程服务器进程运行状态与 PID
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action status `
  -ProjectId "policy-admin"

# 6. 拉取远程节点应用日志末尾 200 行
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action logs `
  -ProjectId "policy-admin" `
  -ServerId "node-1" `
  -Lines 200

# 7. 前端静态产物 (STATIC 模式: policy-web) 本地构建后一键打包 dist 并推送部署
Set-Location "d:\IdeaProjects\policy-center-parent\policy-admin-web" ; npm.cmd run build
powershell -ExecutionPolicy Bypass -File d:\IdeaProjects\policy-center-parent\.agents\skills\quick-deploy\scripts\quick-deploy.ps1 `
  -Action pipeline `
  -ProjectId "policy-web" `
  -SourceDir "d:\IdeaProjects\policy-center-parent\policy-admin-web\dist" `
  -Version "v1.0.4"
```

---

### 原生 `curl` 接口调用方式

#### 模式 A：一键全链路接口 (`POST /api/projects/{projectId}/pipeline`)
一次请求串行完成：**上传解压源码 -> 同步编译打包 -> SFTP 上传产物 -> SSH 远程重启并校验存活**。

```bash
curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/pipeline?version=v1.0.2" \
  -F "file=@./policy-center-src.zip"
```

#### 模式 B：分步调用（上传 -> 编译 -> 部署）

1. **上传源码包 (`POST /api/projects/{projectId}/upload`)**：
   ```bash
   curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/upload?version=v1.0.1" \
     -F "file=@./policy-center-src.zip"
   ```
2. **触发编译 (`POST /api/projects/{projectId}/build`)**：
   ```bash
   # async=false 同步等待编译结果；autoDeploy=false 仅编译归档不触发部署
   curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/build" \
     -H "Content-Type: application/json" \
     -d '{
       "async": false,
       "autoDeploy": false,
       "customBuildArgs": ""
     }'
   ```
3. **SFTP 分发并 SSH 重启 (`POST /api/projects/{projectId}/deploy`)**：
   ```bash
   # 请求体留空 {} 默认部署该项目最近一次成功的构建产物到所有远程节点
   curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/deploy" \
     -H "Content-Type: application/json" \
     -d '{}'
   ```

#### 模式 C：指定历史版本一键回滚 (`POST /api/projects/{projectId}/deploy`)

```bash
# 1. 先查询历史构建记录，获取目标 buildId
curl -k -s "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/builds"

# 2. 指定历史 buildId（可选指定单个节点 serverId 灰度验证）一键回滚
curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/deploy" \
  -H "Content-Type: application/json" \
  -d '{
    "buildId": "b20261026_174740_972",
    "serverId": "node-1"
  }'
```

---

## 阶段四：状态验证、日志排查与远程启停

每次部署或回滚完成后，**必须执行状态检查与日志核验**以确认应用正常提供服务：

1. **检查远程运行状态 (`GET /api/projects/{projectId}/status`)**：
   ```bash
   curl -k -s "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/status"
   ```
   - 核验响应中 `data.overallStatus` 是否为 `"RUNNING"`。
   - 检查 `data.nodes[]` 中每个节点的 `status`（`RUNNING` / `STOPPED` / `FAILED`）、`remotePid`、`deployedBuildId`、`uptime` 与 `commandLine`。
2. **查看远程运行日志 (`GET /api/projects/{projectId}/logs`)**：
   ```bash
   curl -k -s "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/logs?serverId=node-1&lines=200"
   ```
3. **查看编译构建日志（当编译失败 `exitCode != 0` 时）**：
   ```bash
   curl -k -s "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/builds/{buildId}/log?lines=200"
   ```
4. **远程重启与停止**：
   ```bash
   # SSH 远程重启指定节点（省略 serverId 则重启全部节点）
   curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/restart?serverId=node-1"

   # SSH 远程停止指定节点（省略 serverId 则停止全部节点）
   curl -k -X POST "https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy/api/projects/policy-admin/stop?serverId=node-1"
   ```

---

## 常见异常排查指南

| HTTP 状态码 / 现象 | 原因说明 | 解决措施 |
| :--- | :--- | :--- |
| `401 Unauthorized` | 服务端配置了 `quick-deploy.api-token`，但请求未携带或携带了错误的 `X-Deploy-Token` | 在请求头或脚本 `-ApiToken` 参数中传入正确的 Token |
| `400 pom.xml not found` | 上传的源码 ZIP 解压后根目录无 `pom.xml` 或 `build.gradle` | 确保在父工程根目录 `d:\IdeaProjects\policy-center-parent` 下打包，并通过 `subModulePath` 指定子模块 |
| `409 Conflict (busy/locked)` | 该项目正在执行上传或编译任务（项目级 `ReentrantLock` 互斥） | 等待当前构建完成（可通过 `GET /api/projects/{projectId}/builds` 查看状态）后再重试 |
| `404 No executable .jar or .war` | 多模块工程未配置 `subModulePath`，导致在父工程根目录寻找 `target/` | 在项目配置中设置 `"subModulePath": "policy-admin"`（或对应可运行子模块） |
| `500 PROCESS_EXITED_EARLY` | 远程 Java 进程启动后在 `startupVerifySeconds`（默认 3 秒）内异常退出 | 接口报错信息中已自动附带远程 `app.log` 末尾 30 行日志，重点检查端口占用、数据库连接或 JDK 17 路径（`remoteJavaBin`） |

---

## 参考文档与示例

- 完整 REST API 与字段字典：[references/api-reference.md](./references/api-reference.md)
- 保单中心各服务模块 (`policy-gateway` / `policy-query` / `policy-ingest` / `policy-admin`) 注册配置模板：[examples/project-configs.json](./examples/project-configs.json)
- PowerShell 自动化打包推送脚本：[scripts/quick-deploy.ps1](./scripts/quick-deploy.ps1)
