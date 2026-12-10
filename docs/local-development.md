# 本地开发与运行

本文面向新取得代码的开发者。已有维护者候选的固定端口、记录编号和恢复助手见 [本机演示记录](demo-guide.md)，不适用于新克隆。

## 先选择体验范围

| 路线 | 需要什么 | 能体验什么 |
|---|---|---|
| 前端样例 | Node.js、npm、前端依赖 | `/` 和 `/demo`，只在页面内存交互，不调用后端或模型 |
| 基础工作台 | 再加 Java 25、MySQL、私有配置和构建产物 | 登录、投递、面试、日历、问题与学习任务等持久业务 |
| 异步与素材流程 | 再加 RabbitMQ、独立 Worker；素材另需 S3 与媒体核验镜像 | 站内提醒、素材核验与删除，以及明确标注的模拟解析/复盘/计划 |

所有 `127.0.0.1` / `localhost` 地址都指运行者自己的机器，不是公开演示站点。完整媒体环境的首次准备仍有下文所述限制；基础工作台不依赖模型 Key。

## 前端样例

前置：Node.js ≥ 22.22.0、npm。在仓库根目录执行：

```bash
npm --prefix web ci
npm --prefix web run dev -- --port 5173 --strictPort
```

打开 `http://127.0.0.1:5173/demo`。样例不会保存到浏览器存储或账号，刷新或重新进入后重置；页面上的固定日程、预生成报告不是实时业务结果。

`npm ci` 会下载依赖。本文的下载/安装命令由操作者按自己的网络与磁盘条件执行；项目的启停脚本不会代为安装依赖或拉取镜像。

## 基础工作台

### 环境与依赖

后端要求 **JDK 25**，不是仅设置 Java 21 编译目标；构建与运行应使用同一代 JDK。选好本机 JDK 后设置 `JAVA_HOME`，并将其 `bin` 放在 `PATH` 前面。

现有资源管理脚本以 **macOS / Apple Silicon、Docker Desktop 的 `desktop-linux` context** 为参考环境。RabbitMQ、RustFS 和媒体核验环境固定为 `linux/arm64`；其他架构或 Docker context 尚无现成的一键适配，不能把本机验证等同于跨平台保证。前端样例不受这些后端脚本限制。

MySQL 使用 [compose.yaml](../compose.yaml) 中固定摘要的官方镜像。首次需要由操作者准备该镜像，下面的命令会下载：

```bash
docker --context desktop-linux pull \
  mysql:8.4@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902
```

不要用浮动版本替代脚本要求的摘要。后续脚本使用 `--pull never`，缺镜像直接报错；不要绕过归属检查、直接套用 Compose 的默认项目名启动服务。

### 私有配置

在仓库根目录执行一次：

```bash
node scripts/init-local.mjs
```

它生成权限为 `0600` 的 `.env` 和 `.env.app`，随机创建数据库及本地演示密码，不打印密码。任一文件已存在就拒绝，不覆盖旧凭据；已有数据库不能靠删配置重新初始化来重置登录。

| 文件 | 用途 |
|---|---|
| `.env` | 数据库容器凭据，以及数据库/API/网页端口 |
| `.env.app` | JDBC、应用数据库密码、本地账号密码和应用开关 |
| `.env.jobs` | 后续 `jobs.mjs init` 生成的队列连接配置 |
| `.env.assets` | 完整素材环境准备好后由 `assets.mjs init` 生成 |
| `.env.recovery` | 受管恢复采用独立 journal 后的管理配置 |

这些文件和 `.cache/` 不随 Git 分发。配置使用单行 `KEY=value`，不是 shell 脚本；不要加 `export`、执行 `source` 或创建重复键。不要放入 `VITE_*`、提交、日志、截图或前端包，也不要把原件或备份当成普通测试附件上传。

仅体验基础手动业务时，可在 `.env.app` 中明确保持以下开关；编辑已有键，不重复追加：

```properties
OFFERFLOW_ASSETS_ENABLED=false
OFFERFLOW_PARSING_DEMO_ENABLED=false
OFFERFLOW_AGENTS_DEMO_ENABLED=false
OFFERFLOW_OPENAI_MODE=DISABLED
OFFERFLOW_DMXAPI_MODE=DISABLED
```

`local` profile 的模拟解析默认开启，模拟复盘默认关闭；这里显式关闭可选处理能力，避免把缺少 Worker/素材环境误认为完整链路已就绪。配置变化需要重启对应进程，API 与 Worker 必须使用一致配置。

默认端口为 MySQL `33077`、API `8087`、网页 `4187`。若被占用，在首次启动前选择其他空闲端口；修改数据库端口时，也要同步 `.env.app` 中业务与测试 JDBC URL。脚本拒绝使用 `33067/8080/4173`，不会抢占端口或停止无关服务。

### 构建与启动

前端安装完成后构建：

```bash
npm --prefix web run build
```

后端 Wrapper 的分发包和依赖来自 Maven Central；首次执行可能下载 Maven 与 Java 依赖：

```bash
cd server
export MAVEN_USER_HOME="$PWD/../.cache/maven"
./mvnw --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" -DskipTests package
cd ..
```

这是打包命令，不是测试通过声明。缓存完整后可以加 `--offline`；该选项不阻止 Wrapper 在缺少 Maven 分发包时首次下载。不要在 API 或 Worker 仍使用同一个 JAR 时覆盖构建产物，先停止自有运行实例。

在仓库根目录启动：

```bash
node scripts/local.mjs database
node scripts/local.mjs start
```

`start` 检查 JDK、已构建的 `server/target/offerflow-server-0.1.0-SNAPSHOT.jar`、Vite 与 `web/dist`，再验证数据库、API 和网页代理；它不构建、不下载，也不启动独立 Worker。保持该终端打开，没有开机自启或自动重启保证。

默认访问 `http://127.0.0.1:4187/login`。`local` profile 提供 `demo-a`、`demo-b` 两个合成账号，密码取自自己生成的 `.env.app` 中 `OFFERFLOW_DEMO_PASSWORD`，由操作者私下输入。它们不是线上账号，也不应存入前端代码。Flyway 管理数据库迁移，已应用的迁移不要回写。

如需热更新开发，可保留 API，在另一个空闲端口启动前端：

```bash
BACKEND_URL=http://127.0.0.1:8087 npm --prefix web run dev -- --port 4217 --strictPort
```

修改过 API 端口时同步 `BACKEND_URL`。Vite 默认代理目标为 `8080`，不是本地管理脚本的 `8087`；仅看到网页打开不能证明代理已接通。

登录使用 Cookie 与 CSRF，敏感写入还校验当前用户；`X-Expected-User` 只防旧标签页误写，不授予身份。当前会话保存在单个 API JVM 内存中，重启后需重新登录；local profile 的普通 HTTP 配置不能直接用于公网。

## 独立 Worker 与提醒

先有健康的自有 MySQL 和已构建 JAR。按 [compose.jobs.yaml](../compose.jobs.yaml) 准备固定 RabbitMQ 镜像；首次 pull 会下载：

```bash
docker --context desktop-linux pull --platform linux/arm64 \
  rabbitmq@sha256:50df801ac16185a0610c69959ca5f311b391eea6f04a65214f56f585cb1d4515
node scripts/jobs.mjs init
node scripts/jobs.mjs broker
```

`init` 只在 `.env.jobs` 不存在时生成配置，默认回环端口 `56777`。在独立终端中，从仓库根目录、使用相同 JDK 和配置启动：

```bash
node scripts/jobs.mjs worker
```

Worker 是同一 JAR 的独立非 Web JVM。查看本次启动的 `job_runtime_ready`；面试提醒还需要 `reminder_scheduler_ready`。`jobs.mjs status` 只检查 broker，不证明 Worker 或提醒调度器在线；断连失败退出后需要排查并显式重启。

提醒仅为站内通知，不是系统推送或邮件。任务和 Outbox 持久化在 MySQL，RabbitMQ 采用至少一次投递；消息确认、租约和幂等共同处理重复，不提供外部副作用“恰好一次”保证。

## 素材、私有存储与模拟复盘

这条路线需要 [compose.assets.yaml](../compose.assets.yaml) 的固定 RustFS 镜像，以及 [media-verifier.Dockerfile](../ops/media-verifier.Dockerfile) 对应的 FFmpeg/Poppler 核验镜像。核验容器禁用网络、只读且受资源限制；API 与 Worker 都必须有一致的素材配置。

仓库现在提供受版本控制的 [离线包清单](../ops/media-verifier.manifest.json) 与
[校验/本地导入实现](../scripts/media-inputs.mjs)，不再依赖旧工作区的绝对路径或
未跟踪验收清单。**安装包和 Docker 镜像仍不随 Git 分发，也不会被脚本自动下载。**
只有基础工作台需求时，不必准备这些可选组件。

准备媒体环境需要已安装的固定 arm64 Debian 基础镜像
`debian@sha256:65d15c0ac2dd6639a130a05ffaf36b9d60697ef8d07125d79aecaaa9871bc97b`，
以及清单中的 282 个 `.deb`、6 个签名索引文件，共 155,079,313 字节（约 148 MiB）。
清单逐项给出 Debian 官方来源 URL、包版本、相对路径、精确大小和 SHA256；根包固定为
FFmpeg `7:7.1.5-0+deb13u1`、Poppler `25.03.0-5+deb13u4`。
需要首次下载时由操作者另行准备所需文件/镜像；导入命令不联网，也不从其他工作区读取配置。

现有离线包目录须按清单相对路径摆放，例如：

```text
offline-media/
  trixie/dists/trixie/InRelease
  trixie/dists/trixie/main/binary-arm64/Packages.xz
  trixie/pool/...
  trixie-updates/dists/...
  trixie-security/dists/...
  trixie-security/pool/...
```

使用自己已准备好的离线包，在新工作区导入、校验和构建：

```bash
node scripts/assets.mjs prepare-inspector --from /path/to/offline-media
node scripts/assets.mjs verify-inspector-inputs
node scripts/assets.mjs build-inspector
node scripts/assets.mjs init
node scripts/assets.mjs storage
node scripts/assets.mjs status
```

`prepare-inspector` 只复制清单内的原字节到当前工作区 `.cache/media-verifier/`；
源目录不改写，目标已存在即拒绝覆盖。已准备过的工作区直接运行
`verify-inspector-inputs`，不必再导入。多余文件/目录、软链接、缺件、大小或摘要不符
均失败，避免把私有文件带入 Docker 上下文；不要通过删检查来“修好”输入。

清单自身及 Dockerfile 也有固定摘要。`build-inspector` 在每次构建前重新校验，
并确认基础镜像已在本地，然后使用 `--pull=false --network=none --platform=linux/arm64`。
构建使用 `--no-cache`，让 APT 每次实际重新验证索引，而非复用以前的成功层；
`--force-rm` 只清理本次构建的中间容器，不清理现有服务或数据卷。
本地导入仍使用私有目录/文件权限；Dockerfile 仅在镜像内部为这些已核验的公开包
补足读取/目录遍历权限，让 APT 的低权限 `_apt` 用户正常读取索引，不关闭其沙箱。
APT 只访问复制进镜像的 `file:` 仓库，保留 Debian keyring 的签名校验、
固定根包版本和 `Valid-Until` 检查；校验文件摘要不等于已完成 APT 签名验证。
构建日志中的本地 `file:` 索引读取不是网络下载。

**快照会过期：** 此包组的 `trixie-security` 索引有效至
2026-12-08 19:40:01 UTC，`trixie-updates` 有效至 2026-12-09 08:14:59 UTC。
过期、签名错误或官方旧文件已不可取得时会失败；需要维护者审查更新后的整套
清单、Dockerfile 摘要及对应离线包，不能禁用日期/签名检查、修改时钟或自动换版本。
这不是跨平台或永久可重建保证；目前适用范围仍是 macOS/arm64 Docker Desktop。

2026-12-07 已在另一处干净源码副本实际验证本路线：288 个文件导入/校验、无缓存的
离线 APT 构建，以及非 root 容器中的合成 WAV 探测/解码、单页 PDF 信息/文本提取均通过；
7 项定向测试通过。首次重建暴露的 `_apt` 读取权限问题已按上述方式修复。
失败、自审和执行来源保留于 [任务记录 §46](../task.md#46-媒体离线输入可移植性与真实重建2026-12-07)；
这些结果不替代真实语音识别、模型质量或其他平台验证。

`init` 要求归属匹配的核验镜像，且不覆盖已有 `.env.assets`；存储默认回环端口 `9007`，不开放控制台。未授权访问 S3 根路径返回 `403 AccessDenied` 是预期的私有存储行为，不是账号登录错误。

准备齐全后，在 `.env.app` 中开启 `OFFERFLOW_PARSING_DEMO_ENABLED=true` 与 `OFFERFLOW_AGENTS_DEMO_ENABLED=true`，由 `.env.assets` 提供启用的素材配置；API 与 Worker 一起重启。继续保持 OpenAI/DMX 为 `DISABLED`。

模拟解析与复盘用确定性本地实现，不能当成语音/图片识别或模型质量证明；`DEMO_CREDIT` 不是人民币账单。Spring AI 标志只表示受控文本适配代码接线，不能代表实际外联成功。DMX 的 `EXTERNAL` 默认关闭，仅下述明确批准的文字契约可准入；OpenAI 外联要求显式端点、费率/预算和策略确认，尚未完成真实验收。本指南保持两者关闭，本地演示不需要真实 Key。

真实协议的估算、预留、未知用量和供应商账单含义不同；超时或用量未知不能按零费用重试。相关实现见 [UsageBudgetService](../server/src/main/java/dev/offerflow/parsing/UsageBudgetService.java) 和 [providers/](../server/src/main/java/dev/offerflow/providers/)。

## 可选本机中文语音识别（默认关闭）

`LOCAL_ASR / apple-speech-v1` 是解析专用的 Apple SpeechTranscriber 路径，
不是 DEMO 或云端协议。仅适用于 macOS 26+、已安装中文 `zh_CN` 语音资产的主机；
没有安装、麦克风授权或云端回退入口，不支持任意部署平台。
只处理已上传并核验的单声道 16 kHz、16 位 PCM WAV，最多 2 MiB / 60 秒。
模型权重版本未公开；系统版本不能冒充权重版本。

若本机已有相应 Swift/SDK，可在本工作区离线编译并核对
[`scripts/apple-speech-transcriber.swift`](../scripts/apple-speech-transcriber.swift)：

```bash
mkdir -p .cache/native-asr/module-cache
swiftc -sdk "$(xcrun --show-sdk-path)" -module-cache-path .cache/native-asr/module-cache \
  scripts/apple-speech-transcriber.swift -o .cache/native-asr/transcriber
chmod 700 .cache/native-asr/transcriber
shasum -a 256 .cache/native-asr/transcriber
```

不要因缺工具/SDK/资产而自动下载。操作员在自己的 API 与 Worker 私有配置中使用
同一可执行物和实际摘要，重启后检查 `/api/parsing/capabilities`：

| 配置 | 默认值 | 含义 |
|---|---|---|
| `OFFERFLOW_LOCAL_ASR_ENABLED` | `false` | 明确启用本机解析；不启用任何文字模型 |
| `OFFERFLOW_LOCAL_ASR_EXECUTABLE` | 空 | 本工作区实际编译产物的绝对路径 |
| `OFFERFLOW_LOCAL_ASR_EXECUTABLE_SHA256` | 空 | 上述文件的实际 SHA256，不填示例值 |

可执行物必须为普通可执行文件，且不能被 group/other 写入。就绪探测只查询已安装资产。
平台、摘要或探测不符时显示不可用，不补装或降级。页面另须确认本机读取范围；
策略指纹绑定可执行物、语言、格式、输入/输出/时间边界，旧同意不能升级。
外部 OpenAI/DMX 仍保持 `DISABLED`，不向此进程传递模型凭据。

处理沿用上传核验、Job/Worker、租约/原件版本围栏、并发槽和持久调用计数。
每个识别 Job 最多执行一次，不自动重识别；显式重试保留原组身份与6次上限，
不是清空账本。`LOCAL_NO_FEE` 表示无供应商收费，所有金额为0；
它不是模拟额度、CNY实扣或本机硬件成本估算，不改变外部 UNKNOWN 的保留规则。
子进程受限时、输出大小和父进程存活检查，取消/失效后不发布迟到正文。

成功结果保留原识别字词、时间区间、原件摘要、识别器摘要与OS信息。
采用为证据仍须用户确认已完成的解析与版本，人工修订不能改变来源性质。
时间未经人工核对，不提供可信原件跳转；解析成功也不代表复盘/计划或语义质量通过。
已用一份新19.831秒合成录音，在隔离API、独立Worker、MySQL、Rabbit及原件存储
中完成一次实际本机识别、证据采用和1280/390宽页面观察。初次准备发现Worker
显式导入遗漏，修复后复用同一音频；失败阶段没有发起识别。识别误字原样保留，
未运行文字模型、未生成报告或计划。临时实例已清理，默认配置及两套既有展示未改。
精确源码、产物、失败与验证记录见 [任务记录 §62](../task.md#62-默认关闭的本机asr产品接入)。

## 状态、停止与排查

从仓库根目录分别检查已经配置的组件：

```bash
node scripts/local.mjs status
node scripts/jobs.mjs status
node scripts/assets.mjs status
```

只运行自己已配置的组件命令。`local status` 的数据库/API/代理健康，不等于 Worker、存储、解析或模型健康。工作区路径决定资源归属；不要移动目录后用新归属接管旧容器，也不要手改运行身份记录。

停止顺序：先在 Worker 终端按 Ctrl+C，再停止 API/网页/数据库，最后停止自己启动的 broker 与存储：

```bash
node scripts/local.mjs stop
node scripts/jobs.mjs stop-broker
node scripts/assets.mjs stop-storage
```

这些入口检查自有资源并保留数据卷；未启用的组件不用执行。`local stop` 不管理 Worker、RabbitMQ 或 S3。不要使用按进程名批量杀进程、`docker compose down -v` 或删除私有配置来处理普通启动失败。

| 现象 | 先检查 |
|---|---|
| 网页可开，但登录显示服务不可用 | 数据库/API 是否健康、Vite 的 `BACKEND_URL` 是否匹配；不要把 `503` 当密码错误 |
| 任务一直等待 | broker 状态、本次 Worker 日志、租约和派发状态；不要靠重复提交生成新任务 |
| 提示版本或排期冲突 | 刷新读取当前记录后重新审核；不要覆盖别人的变更或重复执行已完成提交 |
| 素材不可用或解析按钮不可用 | 核验镜像、S3、API/Worker 的一致开关；不要用真实模型调用测试基础设施 |

本地管理日志位于 `.cache/local/`，Worker 输出在启动终端。排查时只分享脱敏错误与必要状态，不上传完整私有配置、原件或备份。

## 受管备份与恢复

这是维护操作，不是普通启动步骤，也不是进程重启。入口为 [recovery.mjs](../scripts/recovery.mjs)；先阅读 [设计文档](../design.md) 和 [既有验收记录](../task.md)，确认目标数据库、原件存储、归属和备份范围。

修改型恢复命令要求目标 API、Worker 及其他数据库客户端停止，管理侧确认零业务连接；MySQL 和自有存储本身仍须就绪。若通过 `local stop` 停了数据库，可用 `local.mjs database` 只恢复数据库，勿同时启动应用。

| 命令 | 作用 |
|---|---|
| `node scripts/recovery.mjs initialize` | 首次纳入受管恢复，建立独立管理配置与 journal；不是日常初始化按钮 |
| `node scripts/recovery.mjs status` | 读取恢复门禁状态 |
| `node scripts/recovery.mjs backup` | 创建有摘要绑定的应用库备份与同私有存储内的原件副本 |
| `node scripts/recovery.mjs restore BACKUP_UUID` | 用指定备份恢复应用库，先隔离，再重放删除及清理；会改写目标数据 |
| `node scripts/recovery.mjs resume` | 继续已隔离、未完成的恢复 |
| `node scripts/recovery.mjs retry-cleanup` | 对当前恢复中失败的清理做受控重试 |

`BACKUP_UUID` 必须替换为本工作区实际备份编号。可在动作前指定 `--config FILE` 和 `--jar JAR`，仅使用归属明确、权限受限的本地配置与已核对的包。`abort-backup UUID` 处理未完成备份；`unlock` 只清除确认失效的命令锁，不开放恢复门禁。

**不要回滚独立 journal、手动删门禁或跳过删除重放。** 清理未完成时不得开放服务；恢复后仍需显式启动 API/Worker。费用账本可能回退时，新的付费协议调用继续被阻止，不能清零解锁。原件副本仍在同一私有存储，不是离站容灾，也不承诺删除供应商侧副本。

## 开发验证与 API 契约

变更流程是实现与测试编写、固定版本、自审与修正，再运行相关单元和联调验证。历史结果只对应记录中的代码与环境。

```bash
npm --prefix web run typecheck
npm --prefix web run test:unit
node --test scripts/local.test.mjs scripts/jobs.test.mjs
```

后端使用 POM 中的 Surefire/Failsafe；在准备好的 Maven 环境中按改动选择 `-Dtest=类名 test`。真实数据库集成用例读取独立的 `OFFERFLOW_TEST_DB_URL`，可用 `node scripts/local.mjs test-database` 在自有容器内准备测试库权限；它们会写测试数据，不能指向日常或演示数据。

`verify` 默认排除了若干队列、素材、恢复与 Agent 专项 IT，不能将它的成功等同于完整系统验收。精确命令及环境见 [task.md](../task.md)，评测数据、来源绑定与覆盖边界见 [evals/README.md](../evals/README.md)。

API 契约在 [openapi.yaml](../api/openapi.yaml)。修改后同步生成前端类型，并检查调用方：

```bash
npm --prefix web run generate:api
```

## DMXAPI 文字复盘契约（默认关闭）

`qwen-plus-text-2026-12-09-v1` 只开放经过操作员明确批准的文字 REVIEW；
不是把所有 `EXTERNAL` 配置变成可用。端点必须是
`https://www.dmxapi.cn/v1`（允许显式443端口），模型只能是 `qwen-plus`；
不允许重定向、代理、其他路径或查询参数。请求固定 Bearer、`n=1`、
`stream=false`、`enable_thinking=false`、`enable_search=false` 和 JSON 对象输出。
默认输出上限为2048 tokens，整份请求最多131072字节；原响应262144字节、
文本20000字符及单次调用超时边界保持不变。

新增配置的出厂值如下；仅设置模式或填入Key都不能代替批准：

| 环境变量 | 默认值 | 含义 |
|---|---|---|
| `OFFERFLOW_DMXAPI_EXTERNAL_CALLS_APPROVED` | `false` | 操作员已经取得该批次外联/费用许可；不是请求用户授权的开关。 |
| `OFFERFLOW_DMXAPI_APPROVAL_REFERENCE` | 空 | 可核对的批准引用，限1–160个ASCII标识符字符；不能填写Key。 |
| `OFFERFLOW_DMXAPI_REVIEW_CONTRACT_VERSION` | 空 | 必须精确为上述文字契约版本。 |
| `OFFERFLOW_DMXAPI_EXTERNAL_REVIEW_MAXIMUM_MICROS` | `0` | 单次持久预留，至少283205微元且不超过run预算。 |

以下只是**仍然关闭**的配置准备示例，不含凭据，不是收费许可：

```properties
OFFERFLOW_DMXAPI_MODE=DISABLED
OFFERFLOW_DMXAPI_ENDPOINT=https://www.dmxapi.cn/v1
OFFERFLOW_DMXAPI_REVIEW_ENABLED=true
OFFERFLOW_DMXAPI_REVIEW_MODEL=qwen-plus
OFFERFLOW_DMXAPI_AUDIO_ENABLED=false
OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE=ENV
OFFERFLOW_DMXAPI_KEYCHAIN_READ_APPROVED=false
OFFERFLOW_DMXAPI_EXTERNAL_CALLS_APPROVED=false
OFFERFLOW_DMXAPI_APPROVAL_REFERENCE=
OFFERFLOW_DMXAPI_REVIEW_CONTRACT_VERSION=qwen-plus-text-2026-12-09-v1
OFFERFLOW_DMXAPI_EXTERNAL_REVIEW_MAXIMUM_MICROS=300000
OFFERFLOW_DMXAPI_MAX_OUTPUT_TOKENS=2048
OFFERFLOW_DMXAPI_REQUEST_BUDGET_MICROS=3000000
OFFERFLOW_DMXAPI_OWNER_DAILY_BUDGET_MICROS=3000000
OFFERFLOW_DMXAPI_GLOBAL_DAILY_BUDGET_MICROS=3000000
```

取得新批次明确许可后，才可在自有私有配置中填写批准引用并开启
`EXTERNAL` / `EXTERNAL_CALLS_APPROVED`，经已批准的后端路径注入凭据；
不用含真实Key的配置做“未批准启动检查”。启动脚本会加载配置文件，而Java凭据供应器
在契约未就绪时不会取Key或发送HTTP。不要将Key放进命令行实参、前端、Git、日志或证据，
也不保存Key摘要。若改用KEYCHAIN，需要单独允许对应的凭据读取，不能隐式回退。

这里283205微元是按普通官网公示契约、140000输入及10000输出的保守计费包络，
输入/缓存创建/缓存命中价格保守累加并加5微元舍入余量；前提是普通公示合同适用且
供应商遵守它。300000微元是本地预留，**不是供应商平台硬限额或实扣**。
主usage必须是有界整数、输入输出总和正确；仅接纳已观察的10个数字零占位、
一个明确null占位及未核验的字符串 `cost`。非零、错型、未知用量仍拒绝；
`cost` 任意值不解析、不写入业务结果或检查点。成功响应也按UNKNOWN持有全部预留，
`settled_micros=0` 不代表免费。

模式、端点、模型、输出上限、CNY边界、批准引用、契约版本及凭据来源进入现有
policy/consent指纹；改变这些设置后必须取得新同意，旧LOOPBACK同意不能升级。
轮换真实令牌也应使用新的批准引用，而不是记录Key摘要。原LOOPBACK指纹及桩计价保留。
在此EXTERNAL契约下，DMX AUDIO始终不可用，不发送音频、图片/PDF原件或其他多模态内容。

业务仍走 `POST /api/analyses` → Job/独立Worker → Spring AI ChatClient →
DmxApiChatModel → DmxApiClient。复用每run最多8模型请求、20只读工具、180秒活动时间、
持久预留及恢复费用门禁。示例每次0.30元预留，8次最多占2.40元，run与日预算为3元；
不能通过另建run、清零UNKNOWN或恢复旧账本绕开它。单个模型动作只发一次HTTP，
没有客户端网络重试；这不等于取消既有Job恢复/重试机制，它们仍受相同持久动作与预算约束。

下一真实业务验收只准备一个无个人信息的合成文字场景：使用独立API/Worker及自有
数据库、队列和存储。用已有本地合成素材作为来源载体，经现有DEMO解析、证据导入与
人工订正入口建立文字版本；不是导入免登录样例页，更不是识别原件。保留DEMO/人工编写
来源，明确选定文字不是录音实录，也不代表候选看过PNG。
只发送业务输入和实际检索到的证据，不发送gold、control或期望答案；
从有引用的复盘生成计划草稿后，仅查看页面，不确认计划、不新建正式任务/日程。
实际素材ID、证据版本、policy、幂等键与run ID须在该隔离环境中绑定。
WAIT、失败、超时或UNKNOWN都如实保留，不人工重试或另建第二个run充作成功。

最初完成的离线/回环验证见 [task.md §53](../task.md#53-java-文字复盘契约与本地产品链路2026-12-09-utc)。
独立短文本三次预检已关闭，不能再调用其 `send` 或重置台账。
随后单独批准的1个run/最多8请求/总CNY3已执行并关闭：8次业务决定结构拒绝，
最终MODEL_LIMIT，UNKNOWN持有2400000微元，无有效报告或草稿；实际费用未知。
原件见 [task.md §54](../task.md#54-首个真实文字产品run结构拒绝与有界停止2026-12-10-utc)。
所有本批收费入口已停，剩余内部预算不允许另建run；32文字批次尚未批准。
没有新授权就不读取真实Key、不启动供应商请求，不能用前一批批准重跑。

### Decision合同与结构修复

DMX的每个业务决定都必须包含 `kind`、`tools`、`report`、`missing_information` 和
非空白 `summary`。不用的字段必须为JSON `null`，不是空数组或省略：

| kind | tools | report | 顶层missing_information |
|---|---|---|---|
| TOOLS | 1–5个合法只读工具 | null | null |
| CONTINUE | null | null | null |
| WAIT | null | null | 与当前提供的非空缺失信息列表完全相同 |
| REPORT | null | 合法且引用已选版本的报告 | null |

REPORT的证据局限放在 `report.missing_information`；不能因证据描述不完整而伪造WAIT。
这些分支只用于DMX业务工具协议，不改变OpenAI的原生工具协议，最终仍由既有
`AgentRules`、来源校验和检查点规则严格拒绝无效输出，不替模型纠正字段。

结构拒绝现在通过既有动作摘要保存有界诊断，例如
`NULL_REQUIRED|$.missing_information|ARRAY`。下一请求只收到固定错误分类、
已知根字段路径/类型及可信修复指导，仍校验owner/run/input归属，最多8条。
不保存或转发拒绝正文、任意字段名/值、异常消息、cost或凭据。
旧摘要或无法安全细分的拒绝只给出固定的未细分分类，不猜原始内容。
后续模型动作继续使用原run的剩余调用/时间/UNKNOWN预留，不增加网络重试或另建run。
已完成动作保留原检查点，不因修复反馈而重放。

本地旧源负例、19项定向Java单元与2项HTTP/MySQL回环实例的执行来源见
[task.md §55](../task.md#55-dmx-decision契约与拒绝反馈修复2026-12-10-utc)。
这不证明修复后真实模型会成功，也不改变已关闭批次的失败或费用记录。
