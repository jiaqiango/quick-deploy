# Quick-Deploy REST API 与数据字典完整参考

## 1. 通用约定

- **默认服务根地址 (`BaseUrl`)**：`https://eclaim-test.tpi.cntaiping.com/api/repair-app/deploy`
- 通过 HTTP 或 HTTPS（跳过 SSL 证书校验）以及发行包中的 `quick-deploy-api-client.jar` 调用，始终启用报文加密。下面的路径、方法和参数是加密报文中的业务字段。
- 服务端配置 `quick-deploy.api-token` 时，通过环境变量 `QUICK_DEPLOY_API_TOKEN` 提供令牌。客户端会将其放入密文。
- **统一响应包结构 (`ApiResponse<T>`)**：
  ```json
  {
    "code": 200,
    "message": "OK",
    "data": { ... },
    "timestamp": "2026-10-26T18:00:00"
  }
  ```
  - `code == 200` 表示成功；非 `200`（如 `400`、`401`、`404`、`409`、`500`、`504`）表示失败，`message` 中包含具体原因及末尾错误日志。

---

## 2. 接口清单总览（相对于 `BaseUrl`）

| 分类 | 方法 | 路径 | 说明 |
| :--- | :--- | :--- | :--- |
| **项目管理** | `POST` | `/api/projects` | 新增或全量更新项目及远程 SSH 服务器配置 |
| **项目管理** | `GET` | `/api/projects` | 查询所有已注册项目配置列表 |
| **项目管理** | `GET` | `/api/projects/{projectId}` | 查询单个项目配置详情 |
| **源码上传** | `POST` | `/api/projects/{projectId}/upload` | `multipart/form-data` 上传 `.zip` 源码包并解压至编译工作区 |
| **编译构建** | `POST` | `/api/projects/{projectId}/build` | 触发 Maven/Gradle 编译并将产物归档至 `releases/{buildId}/` |
| **编译构建** | `GET` | `/api/projects/{projectId}/builds` | 查询项目历史构建记录列表（按时间倒序） |
| **编译构建** | `GET` | `/api/projects/{projectId}/builds/{buildId}` | 查询单次构建记录详情（状态、耗时、产物路径） |
| **编译构建** | `GET` | `/api/projects/{projectId}/builds/{buildId}/log` | 查看单次构建的 Maven/Gradle 编译输出日志（参数 `lines`，默认 200） |
| **远程部署** | `POST` | `/api/projects/{projectId}/deploy` | 通过 SFTP 上传构建产物至目标服务器并通过 SSH 远程重启（支持指定历史 `buildId` 回滚） |
| **全链路发布** | `POST` | `/api/projects/{projectId}/pipeline` | 一键串行完成：上传源码 ZIP -> 同步编译 -> SFTP 上传 -> SSH 重启 |
| **远程运维** | `GET` | `/api/projects/{projectId}/status` | 通过 SSH 实时探测所有远程服务器上的进程存活状态、PID、运行时长与启动命令 |
| **远程运维** | `GET` | `/api/projects/{projectId}/logs` | 通过 SSH 实时读取远程服务器上的 `logs/app.log` 末尾日志（参数 `serverId`、`lines`） |
| **远程运维** | `POST` | `/api/projects/{projectId}/restart` | 通过 SSH 远程重启项目进程（参数 `serverId` 可选） |
| **远程运维** | `POST` | `/api/projects/{projectId}/stop` | 通过 SSH 远程优雅停止项目进程（参数 `serverId` 可选） |

---

## 3. 请求参数详解

### 3.1 项目配置请求 (`POST /api/projects` - `ProjectRequest`)

| 字段名 | 类型 | 必填 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `projectId` | `String` | 是 | - | 项目唯一标识，正则 `^[a-zA-Z0-9_-]{2,64}$` |
| `name` | `String` | 是 | - | 项目中文名称 |
| `buildTool` | `String` | 否 | `"MAVEN"` | 构建工具：`"MAVEN"`、`"GRADLE"` 或 `"STATIC"`（前端编译好的静态站点文件） |
| `buildArgs` | `String` | 否 | `"clean package -DskipTests"` | 构建命令参数 |
| `offlineBuild` | `Boolean` | 否 | `false` | 是否开启离线构建（Maven 自动追加 `-o`，Gradle 自动追加 `--offline`） |
| `mavenSettingsPath` | `String` | 否 | `""` | 编译机上的内网 Maven `settings.xml` 绝对路径（自动追加 `-s <path>`） |
| `jdkHome` | `String` | 否 | `""` | 编译机上用于编译该项目的自定义 `JAVA_HOME` 目录路径 |
| `subModulePath` | `String` | 否 | `""` | 多模块工程的目标子模块相对路径（如 `"policy-admin"`），Maven 编译自动追加 `-pl <subModulePath> -am` 并在该子模块下查找产物 |
| `artifactRelPath` | `String` | 否 | `""` | 显式指定编译产物相对源码根目录的路径（如 `"policy-admin/target/policy-admin-0.1.0-SNAPSHOT.jar"`）；留空则自动扫描 `target/` 或 `build/libs/` 下体积最大的可执行胖包 |
| `jvmOpts` | `String` | 否 | `"-Xms256m -Xmx512m"` | 远程启动 Java 进程时的 JVM 参数 |
| `appArgs` | `String` | 否 | `""` | 远程启动 Java 进程时的应用参数（如 `"--spring.profiles.active=sit"`） |
| `healthCheckUrl` | `String` | 否 | `""` | 预留健康检查地址 |
| `remoteServers` | `Array` | 是 | - | 部署目标节点列表（至少配置 1 个，可混用远程与本机节点），元素结构见下表 |

#### `RemoteServerConfig` 部署节点配置字段

| 字段名 | 类型 | 必填 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `serverId` | `String` | 否 | `"default"` | 节点唯一标识（如 `"node-1"`、`"node-2"`） |
| `nodeType` | `String` | 否 | `"SSH"` | 部署位置：`"SSH"`（远程服务器，SFTP + SSH）或 `"LOCAL"`（Quick-Deploy 所在本机，产物复制 + 本机 bash，无需 SSH 凭据） |
| `host` | `String` | 条件 | - | `nodeType = "SSH"` 时必填：远程服务器 IP 或主机名；`LOCAL` 由服务端归一化为 `localhost` |
| `port` | `Integer` | 否 | `22` | SSH 端口（`LOCAL` 节点归一化为 `0`） |
| `username` | `String` | 条件 | `"root"` | `nodeType = "SSH"` 时必填：SSH 登录用户名；`LOCAL` 记为服务运行账号 |
| `authType` | `String` | 否 | `"PASSWORD"` | 认证方式：`"PASSWORD"`（密码认证）或 `"PRIVATE_KEY"`（私钥认证）；`LOCAL` 节点忽略 |
| `password` | `String` | 条件 | - | `nodeType = "SSH"` 且 `authType = "PASSWORD"` 时的 SSH 密码；`LOCAL` 节点无需填写（传入会被清空） |
| `privateKeyPath` | `String` | 条件 | - | `authType = "PRIVATE_KEY"` 时，**编译服务器本地**的私钥文件路径（如 `"/root/.ssh/id_rsa"`） |
| `privateKeyPassphrase` | `String` | 否 | - | 私钥口令（若私钥有加密口令则填写） |
| `remoteDeployDir` | `String` | 是 | - | 目标节点上的应用部署根目录（如 `"/tpsys/applications/apps/policy-admin"`）；`LOCAL` 节点须为本机绝对路径且不能是 `/`、`/etc`、`/usr`、`/var`、`/home` 等系统目录 |
| `remoteJavaBin` | `String` | 否 | `"java"` | 目标节点上的 Java 可执行文件路径（如 `"/usr/local/jdk17/bin/java"`） |
| `customRestartCommand` | `String` | 否 | `""` | 自定义重启命令（如 `"systemctl restart policy-admin"`）；留空则使用内置 PID 优雅停机 + `nohup java -jar` 托管启动 |
| `customStopCommand` | `String` | 否 | `""` | 自定义停止命令；留空则按 `{remoteDeployDir}/run/app.pid` 自动执行 `kill -15` -> `kill -9` |

> `LOCAL` 本机节点依赖 `bash`（Linux / macOS / WSL），目录结构与远程一致（`releases/{buildId}`、`run/app.pid`、`run/current.build`、`logs/app.log`），`/deploy`、`/restart`、`/stop`、`/status`、`/logs` 与回滚用法完全相同。

---

### 3.2 编译请求 (`POST /api/projects/{projectId}/build` - `BuildRequest`)

| 字段名 | 类型 | 必填 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `async` | `Boolean` | 否 | `false` | `false`：同步阻塞等待编译完成并返回结果；`true`：立即返回 `PENDING` 状态的 `buildId`，后台异步编译 |
| `customBuildArgs` | `String` | 否 | `""` | 本次构建临时覆盖的构建参数；留空则使用项目配置的 `buildArgs` |
| `autoDeploy` | `Boolean` | 否 | `false` | 编译成功后是否自动触发 SFTP 上传与 SSH 远程重启 |

---

### 3.3 部署与回滚请求 (`POST /api/projects/{projectId}/deploy` - `DeployRequest`)

| 字段名 | 类型 | 必填 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `buildId` | `String` | 否 | 最新成功构建 | 指定要部署或回滚的构建号（如 `"b20261026_174740_972"`）；留空默认取项目的 `latestBuildId` |
| `serverId` | `String` | 否 | 全部节点 | 指定只部署到某一台远程服务器（可填 `serverId` 或 `host`）；留空默认同步部署到所有 `remoteServers` |
| `customJvmOpts` | `String` | 否 | `""` | 本次部署临时覆盖的 JVM 参数 |
| `customAppArgs` | `String` | 否 | `""` | 本次部署临时覆盖的 Spring Boot / 应用启动参数 |
