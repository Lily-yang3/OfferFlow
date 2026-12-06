# OfferFlow

面向应届生的全栈求职管理与面试成长应用。目标是打通投递、日程、多模态面试复盘、学习计划和人工确认，而不是只有一个聊天接口。

**最新独立本机候选已获协调者直接交接复核：** [产品首页](http://localhost:4218/) · [免登录样例](http://localhost:4218/demo)。前端生产/测试源为 `25d90c0`，API/独立 Worker 复用 §42 已接受的 `1c50210` 包；后端位于 `127.0.0.1:8088`。一次合成素材核验、模拟解析/复盘、草稿审核和明确正式提交已产生可重新打开的待办任务与准备日程。交接发现的“已提交仍提示重审”已修正，当前检查与原提交结果分开显示；本机代表流程及该修正均已接受，见 task.md §43.4–43.5。这不是全平台验收或公网发布，原失败记录、执行身份及外部门禁保留。

该候选的独立运行根为 `.cache/verification/latest-demo-2026-12-05/workspace`，只使用其中新生成的合成私有配置；持久工作台登录也使用该目录的演示密码，而不是仓库根目录现有私有配置。免登录样例不需要密码。DMX/OpenAI 均为 `DISABLED`，不读取真实 Key，不发起真实生成，不替换旧共享展示、JAR、dist 或数据。

**2026-12-06 同候选进程恢复及短演示指南已获协调者直接交接复核，原数据保留。** 简短的 [本机演示指南](docs/demo-guide.md) 区分免登录内存样例、登录后的持久 DEMO 与尚未启用的真实 AI，提供原记录只读讲解路线及当前启停方式；接受边界见 task.md §44.4。状态入口为 `node .cache/verification/demo-recovery-2026-12-06/runtime.mjs status`；确需停止时将 `status` 换成 `stop`，入口核对新进程、原容器和卷身份，只停本候选且保留数据。

12 月 5 日的 `candidate.json`、`processes.json`、`stop.mjs` 及前端修正原件保持历史身份，不将旧 PID 用于新服务。新的运行记录、两次只读浏览器结果与失败说明在 `.cache/verification/demo-recovery-2026-12-06/`，摘要见 task.md §44。此次没有业务源码修改、重建、重种或真实模型调用，也没有执行新停机分支；预览保留运行，不承诺关机后仍在线或自动重启。

**现有手动业务、素材/提醒、模拟解析、版本化证据及 T-14/模拟复盘组合均已完成本机分层验证和协调者直接交接复核。** 投递、日历、问题与答案修订、学习任务和完整数据总览可连贯使用；素材支持私有原件、真实核验、重试、双阶段删除，模拟复盘提供持久输入、过程与报告。[task.md](task.md) 保留各阶段原始证据，旧共享展示仍为 `d590357`，见 §30.8–30.12。正式计划确认、原件工作台、实时运行/SSE 和介绍/页面样例已有后续本机交接证据，但尚未切换旧共享展示；真实生成、完整评测与公网交付仍未完成，没有启用收费模型或真实个人资料。

**DMX 环境凭据已接线，认证模型列表查询已成功，生成仍未启用。** 一次经批准的 ENV Bearer 查询返回200并列出 `gpt-4.1-mini`，响应没有费率或限制字段；没有收到余额不足的生成错误，因为生成请求尚未发出。源码/定向结果、实际填写及元数据结果见 task.md §41.9–41.10；`fddf679` 的打包 API/Worker 另完成一次合成配置下的 DISABLED 启停，见 §41.11。认证、启动和账户额度不能替代首次收费前的适用费率与费用上界核对。

**Spring AI 2.0.3 已接入 DMX 文本复盘，完成本机专项验证，已获协调者直接交接复核。** `1c50210` 通过 `ChatClient` / 自定义 `ChatModel` 复用原受控传输、发送围栏、预算和检查点；不让框架另行调用工具、外联或重试。23项后端定向单元、72项前端用例、独立构建及1项真实隔离 HTTP/MySQL/S3 业务闭环通过，原件与限制见 task.md §42。能力标志 `spring_ai_integrated=true` 只表示此框架切片已接线，不表示 DMX 已启用、真实模型有效或整个平台已完成；共享展示没有替换。

**T-15 默认关闭的 OpenAI 协议代码已完成本机离线切片验证，尚未发布。** 音频、图片/PDF 解析和文本/视觉复盘已接入现有原件、任务、账本、证据与草稿链；证据来自合成材料和自有回环协议桩，不是实际识别、模型质量或供应商账单。最终候选 `d7fb12a` 的来源、保留失败和分层结果见 task.md §39、`evals/records/openai-offline-validation-v1.json`；该历史切片未使用 Spring AI，后续 §42 也未迁移 OpenAI Responses 或音频，外部模式需要另行授权。

另已并入 **T-23 离线评测基础**，仅覆盖契约校验和合成输入准备，不是系统或模型质量评测完成；整合记录见 task.md 第 14 节。

**T-25 的13套固定配方和主线80行来源矩阵已整合、封存，完整验收尚未完成。** `75e2fd2` 经直接自审后实际执行五套独立配方，取得23条设计的该源码证据；另37条只重新绑定已接受的历史执行，20条认证设计仍未准入。53个执行器自测不计业务覆盖，也不把五轮 partial 与旧证据合成一次“60/80通过”。索引为 `evals/records/mainline-validation-v1.json`，该有界矩阵已获协调者直接复核；来源差异、逐轮结果、DEL-009恢复边界及复用候选产物见 task.md §38/§38.6。后续 T-15 改变了源码，不把该矩阵改称新源全套通过；旧单元执行历史仍见 §29、§32。

**新源 V17 恢复费用门禁及必要影响回归已完成有界直接复核，未发布。** 产品源 `cdb372c`、评测控制源 `78a2335` 的新索引为 [`mainline-v17-validation-v1.json`](evals/records/mainline-v17-validation-v1.json)：41条当前实际执行（38条配方、2条真实浏览器、1条V17受管恢复）、19条保留原执行身份、20条认证未准入。八套配方的84个Java实例、费用专项及恢复内外断言分开记录，不合成一次60/80全过。新档案已逐成员封存，待协调者完整归档复核；原矩阵/注册表/封存不改，失败、来源与剩余门禁见 task.md §40。

第二批源码验收点为 `d883e8a`：前端 48、后端 47 个单元及 67 个真实 HTTP/MySQL/升级执行全部通过；真实 Chrome 完成 11 组流程、18 张截图。本批未修改 `evals/`，这些数量不代表其 80 个系统设计或 40 个模型质量场景已经执行。

**当前 Java 基线：开发、编译目标和运行统一为 Java 25。** 2026-12-02 按用户决定替代原 Java 21 目标；旧记录中 JDK 25 / release 21、class major 65 和未测真实 Java 21 的事实保留，但 Java 21 不再是当前发布门禁。迁移与验证记录见 task.md 第 19 节；该迁移本身没有验收 T-09，后续专项结果单独见第 20/22 节。

迁移验证源码为 `5000417`：6 个脚本单元、62 个后端单元、89 个真实 HTTP/MySQL/升级/子 JVM 执行通过；实际编译 release 25，打包 JAR 的 121 个自有应用类全部 major 69、minor 0。Oracle JDK 25.0.4 上恢复预览后完成 8 组真实 Chrome 检查，原有业务数据摘要一致。继承测试编译错误及浏览器辅助脚本错误的失败、修正和复查记录均保留，不把本轮兼容验证当作 T-09 或真实 broker 验收。

T-09 离线切片验证源码为 `b411ffd`：20 个任务单元执行、44 个真实 MySQL/HTTP/升级执行通过，包含 6 个真实子 JVM 的恢复实验。已修复发布额度耗尽后无法恢复，以及结构化任务日志因重复字段丢失的问题。当时的 122 个自有类全部为 major 69，原有数据与已应用迁移校验和不变；消息确认仍是测试边界，两个下载批次当时未批准、未下载。后续批准与真实接入另记，不改写该历史。

本轮真实接入冻结点为 `6ce5941`：30 个任务/适配器单元、46 个 MySQL/HTTP/升级执行、12 个真实 broker 执行和 6 个共享启动脚本测试通过。真实版本为 RabbitMQ `4.4.1` / 官方 Java 客户端 `5.30.0`；新包 130 个自有类全部 major 69、minor 0。原数据保留，恢复后的页面在 broker 实际停止时仍完成登录、业务读取与退出。测试注入方式、两个真实失败及修复、11 个测试子 JVM 和保障边界见第 22 节；这些不是 80 个系统注册表的执行结果。

2026-12-02 日历首次使用引导已在 `3eb6279` 完成本机验证，随后通过协调者直接交接复核：未确认时区时显示明确的“先确认时区”主动作，保留 UTC、显式选择和确认；加载失败不冒充首次设置。已确认用户仍可正常新增、编辑。8 个定向交互单元、类型/构建及 8 组真实 Chrome 检查的失败、修正、截图和实际对比度见 task.md 第 23 节。前端更新未重启服务或改动原账号，后续只读复核不冒充另跑测试。

T-10 离线核心 `8e32b55` / 文档 `313a092` 已获协调者直接复核，原记录与其当时的下载门禁保留。随后用户明确批准固定 **327,271,201 字节**批次；真实闭环功能冻结代码为 `298ff6f`。本轮后端 33、前端 24 个定向单元、15 个真实生命周期执行、1 个升级执行和 10 个真实 HTTP/S3/RabbitMQ/生产 Worker 执行通过；补充入口脚本 6 项通过。真实 Chrome 完成空状态准备及 10 组主流程，查看了 1280/320 截图；这些不是 80 个系统注册表的执行数量，也不是模型评测。失败与修正、时间注入和下载落盘验证边界见第 25 节。

最后在 `310dd12` 修正登录页过时的能力说明，明确原件保存/本地核验已可用，转写/OCR/Agent 仍不可用。该单段文案修正经直接复查、既有 10 项业务/登录测试、构建和真实 1280/320 页面核对；仅更新前端静态文件，没有重启 API/Worker 或改变会话和业务数据，补充证据见 task.md 第 25.6 节。

T-11 后端冻结 `604cef1`、最后两处能力文案修正 `0dbd02b` 已更新到本机预览。最终证据包括后端 25 个定向单元、前端 68 个不同单元（文案修正后重跑其中 18 项）、101 个真实 DB/HTTP/升级执行、8 个真实队列/生产 Worker 执行（3 个显式扫描、5 个自动 Quartz 执行），以及 25 项真实 Chrome 断言、10 张最终截图。自动调度使用 `Quartz 2.5.2` JDBC JobStore；其固定四文件、628,926 字节已经单独获批并校验收齐。关闭时的真实数据库锁竞争、故障恢复、失败原始记录和证据边界见第 26 节，不把显式扫描或重复重跑累计成新覆盖。

**T-12 模拟解析已完成本机专项验收、发布及协调者直接交接复核。** 最终生产冻结为 `489ec68`；后端定向单元 33、前端 31、真实核心/升级 20、耦合回归 99、真实存储/队列/生产 Worker 5 项通过，最终 Chrome 为 22 项断言、11 张截图，发布只读检查另 5 项。新面板明确不读取原件内容、不做 ASR/OCR、不调用外部服务；用于演示持久结果、有限重试和模拟用量。本批没有新增下载；冻结、自审、失败修正与证据边界见 task.md 第 27 节，最终复核见 §27.8，不把重跑累计成新覆盖或模型质量成绩。

**T-13 已完成本机实现、专项验证、发布及协调者直接交接复核。** 稳定证据身份、来源版本、追加式纠错、旧版提示和当前面试检索已可操作；模拟来源不会因人工编辑变成真实原件证据，没有可靠定位就明确不可定位。源码冻结 `476ab66`，后端定向单元 49、组合前端 66、组合核心/升级 31、耦合回归 99、真实存储/队列/Worker 6 项；Chrome 最终 24 断言/11 图，发布只读检查另 8 项。组合结果、保留失败、首屏分包图谱和关闭诊断见 task.md §28，最终复核与分层口径澄清见 §28.8，不把不同轮次相加成一次全套。用户已要求持续完成既定首版主线，普通开发不再逐批等待确认，但下载、真实供应商/费用/资料与公网发布仍分别受原关卡约束。

**T-14 与模拟复盘页面已联合验收并发布本机 `d590357`。** 删除区分原件屏障和派生净化，覆盖解析、全部证据版本及关联复盘的历史/当前输入、动作与报告；未知用量和最小审计保留。真实组合浏览器为 34 断言/17 图，发布后的只读页面冒烟另为 14 断言/7 图，不能相加当作新的系统用例数。实际 JAR、V11→V13 数据保留、包来源和完整失败记录见 task.md §30.8–30.12。当前展示仅增加一套明确合成的投递/未排期面试，没有伪造素材或报告；后续计划/正式资源清理须随 T-18 另行整合验证。

**T-18 / T-20 / T-21 与删除视图隔离已进入当前源码，尚未发布新组合。** 计划必须独立审核、获取版本确认后明确提交，支持原意图回执恢复；运行页先读快照，再接收有界事件，断连不自动重做业务。删除前读取生成资源与保留范围，成功回执同步退休本标签页相关缓存、未保存草稿及迟到响应。`7719582` 的后端定向 84 / 106 / 1、前端 159 与 `78d4362` 的七条同测试红→绿、受影响前端 179 分别绑定各自来源，并已获协调者直接交接复核；原始记录见 task.md §33，不累计为一次全套。

**T-19 原件/证据工作台及真实组合已完成本机验证和协调者直接交接复核，尚未发布。** 只有明确载入后才读取原件，支持真实音频播放、图片解码和浏览器原生 PDF；模拟证据不会伪装成可靠时间/页码定位。`9058957` 的 219 个受影响前端用例与 49 项真实组合断言分别封存；`235e498` 修正准备任务通知的完成文案，同一测试文件 8 绿/1 红→9 绿，另有类型检查、独立构建及最终 51 项实际组合断言/19 张截图。组合使用 populated V14→V15、真实 API/S3/RabbitMQ/独立生产 Worker 和 Chrome；来源、两包复用依据、失败、PDF 截图就绪修正与后续接受见 task.md §34，不代表 80 条设计全部通过。4187/8087 仍为 `d590357`，没有替换展示。

**T-28 介绍页与免登录样例已完成本机有界验证及协调者直接交接复核，尚未切换共享展示。** 新源码的 `/` 是产品介绍，`/demo` 是仅在当前页面内存中保存状态的合成工作区；`/applications` 等真实业务入口仍受原认证保护。样例包括投递阶段、只读固定日程、预生成建议的两步确认、临时任务完成/重开和重置。刷新、离开后重新进入会重新开始，不会自动导入账号；不创建后端访客账号，不读写 Web Storage，不上传、不调用模型或发送邮件。`fe11140 → c018500` 保留跨列焦点丢失的组件/真实浏览器红例及最小修正：相同组件断言由8/9到9/9，最终真实 Chrome 全流程61项通过，1280/390/320键盘接续另分别13项通过，不累计为系统设计覆盖。两页三种宽度、双标签页独立状态、刷新、加载失败与显式恢复均有实际记录。它不是已部署的公网网站，也不代表真实模型效果；来源、助手失败与修正、截图和限制见 task.md §36。

**日历跨页旧版本编辑已修正，四项真实浏览器设计已获协调者直接交接复核。** `0bc78fa` 让预约链接先取得当前版本再打开编辑器；相同定向前端测试由86/90到90/90。最终浏览器33项断言覆盖轮次/日历409与迟到读、真实SSE缺失历史回退、同一页面中的旧表单拒绝和已打开报告引用失效，以及真实删除作业两阶段检查点/重试状态。JOB-009证明通用 `cleanup → purge` 作业与删除页面，不冒称多Job-step Agent；33项断言也不是33个系统设计。原始失败、90项的执行范围、10张实际截图与复验入口见 task.md §37 和 `evals/records/browser-validation-v1.json`；§38另记录当前来源绑定，不改写旧运行身份。没有重跑认证专项、调用真实模型或替换4187/8087展示。

有现成前端依赖时，可在空闲本机端口独立查看源码而不启动数据库/API：

```bash
BACKEND_URL=http://127.0.0.1:8087 npm --prefix web run dev -- --port 4217 --strictPort
```

访问 `http://127.0.0.1:4217/` 或 `/demo`；端口占用时停止，不抢占其他进程。`BACKEND_URL` 必须显式指向自己的后端，不沿用 Vite 的默认8080代理；公共样例不使用该地址。进入 `/login` 才属于真实账号流程，需要另外已就绪、与前端相匹配的后端，此独立样例预览不替代最终组合验收。该命令不是下载许可或展示版本替换。正式截图使用独立构建和专用浏览器，不把组件断言当作实际窄屏布局证据。

## 文档与目录

| 路径 | 用途 |
|---|---|
| [prd.md](prd.md)、[design.md](design.md)、[task.md](task.md) | 需求、设计、任务与真实验收记录 |
| `api/openapi.yaml` | 投递、日历、学习、总览、任务、素材、提醒/通知、模拟解析、证据、复盘/事件与计划确认 API；生成 `web/src/api/schema.d.ts` |
| `web/` | React、TypeScript、React Router、TanStack Query、RHF/Zod |
| `server/` | Java 25 开发/编译/运行、Spring Boot、Security、MyBatis-Plus、Flyway |
| `compose.yaml` | 独立、固定摘要的 MySQL 8.4 LTS，仅绑定本机 |
| `compose.jobs.yaml`、`scripts/jobs.mjs` | 固定摘要 RabbitMQ、归属保护与显式独立 Worker 入口，不隐式下载或自动重启 |
| `compose.assets.yaml`、`scripts/assets.mjs`、`ops/media-verifier.Dockerfile` | 固定私有 RustFS、受控离线 FFmpeg/Poppler 镜像构建与归属保护，不隐式下载 |
| `scripts/init-local.mjs` | 一次性生成本地密码；不覆盖现有凭据 |
| `scripts/local.mjs` | 本工作区专用的数据库、启动、状态和停止入口，不下载或清库 |
| [evals/README.md](evals/README.md) | Node 内建模块实现的离线校验、input/control/gold 准备、历史记录与复跑说明 |
| `.cache/` | 本地依赖、日志和验证输出，不纳入 Git |

精确版本以锁文件和 POM 为准。Spring Boot `4.1.2`、Maven `3.10.1`、MyBatis-Plus `3.5.18`、Spring AI `2.0.3`；JUnit 随 Boot BOM 管理。Spring AI 只直接引入 `model` / `client-chat` 及其 BOM，不使用自动创建另一个供应商客户端的 starter。`openapi-typescript@7.13.0` 的 peer 依赖要求 TypeScript 5，因此编译器固定为 `5.9.3`，不使用 `--force` 或 `--legacy-peer-deps` 绕过冲突。

## 本地准备

所有命令在**当前隔离工作区**执行，不进入主工作副本或移动硬盘目录。本批已机械承接 69 个工程文件，复用独立复制的已有 Node/Maven 依赖。Node、npm、JDK 和 Docker 使用本机现有安装。后端要求 **JDK 25 编译，Java 25 运行，Maven release 25**；本机复用已安装的 Oracle JDK 25.0.4，不下载 Java 21，不承诺其他 Java 大版本兼容。

首次安装会下载依赖。当前已批准并补齐 M0、T-02–T-04、task.md 第 22.1 节的 T-09、第 25.1 节的 T-10、第 26.1 节的 Quartz 固定批次，以及第 42.1 节的 Spring AI 2.0.3 明确依赖批次；清单外依赖、镜像、浏览器、模型、数据集和全局工具仍需单独确认。不要把此 README 的命令示例理解为新的下载授权。

### 1. 私有配置与数据库

仅首次、且两个文件均不存在时运行：

```bash
node scripts/init-local.mjs
```

`.env` 供 Compose 使用，`.env.app` 供后端使用。两者权限为 `0600` 且被 Git 忽略。脚本生成独立随机密码，不打印内容，不把密码打包进前端。不要重复初始化、覆盖文件、复制进示例配置或上传这两个文件。

私有样例默认使用数据库 `33077`、API `8087`、前端 `4187`。修改端口时需同步 `.env` 与 `.env.app` 的 JDBC URL。新入口会拒绝占用原演示端口 `33067/8080/4173`，也不会自动换端口、停止其他程序或重置密码。先手动启动已有 Docker Desktop，然后复用已安装的固定 MySQL 镜像：

```bash
node scripts/local.mjs database
node scripts/local.mjs test-database
```

项目名为 `offerflow-<工作区路径摘要>`，容器和数据卷都带有该工作区的归属标签。所有检查有超时，镜像缺失直接失败，`pull_policy: never` 与 `--pull never` 禁止隐式拉取。测试库 `offerflow_test` 与日常 `offerflow` 分开；升级实验创建 `offerflow_upgrade_*` 的合成测试库。只在本工作区专用容器内准备这些权限，不接触原演示库。旧 `compose.yaml` 的手动默认名仍兼容历史操作，**本批只使用有归属保护的脚本入口，不直接执行默认 compose up/stop**。

### 2. 前端与 Maven

```bash
npm --prefix web run generate:api
```

生成后的 `src/api/schema.d.ts` 纳入源码；修改 API 后重新生成，不手改该文件。本批复用现有 `web/node_modules`，不运行安装。如果新环境缺依赖，先申请具体下载批次，不用 `npx` 临时下载。

每个后端终端都需设置实际 JDK 与缓存位置：

```bash
cd server
# 本机已有的 JDK 25；其他机器改为自己已安装的 JDK 25 路径。
export JAVA_HOME="/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
export MAVEN_USER_HOME="$PWD/../.cache/maven"
export TMPDIR="$PWD/../.cache/tmp"
mkdir -p "$TMPDIR"
```

`JAVA_HOME` 必须指向已安装的 JDK 25。POM 的 `java.version=25` 经现有 Spring Boot 父 POM 设置 `maven.compiler.release=25`，不启用预览语言特性。Wrapper 校验固定 Maven 分发包的 SHA-256，项目 Maven 设置只使用已批准的 Central，不改全局 Maven 配置或升级依赖。

## 构建、启动与登录

生产与测试代码先按第 13 节固定版本并审查，再进行单元/构建/联调。若本工作区正在使用目标 JAR，先停止自有 Worker，再在根目录运行 `node scripts/local.mjs stop`，保留数据后再打包；`verify` 同样包含打包，不能覆盖仍在运行的 JAR。在 `server/` 准备好缓存路径与实际 `JAVA_HOME` 后：

```bash
./mvnw --offline --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" \
  -DskipTests package
```

上面只是单元已验收后的打包示例，不能用 `-DskipTests` 代替验收。Wrapper 运行前必须已存在已批准的 Maven 分发包；离线 Maven 缺依赖时停止，不自动安装。

返回当前工作区根目录：

```bash
cd ..
npm --prefix web run build
node scripts/local.mjs start
```

启动入口先用有界版本检查确认所选 Java 为 25；非 25、缺失或不可识别时，在创建运行记录或启动数据库/服务前明确失败。每个新终端都需设置上述 `JAVA_HOME`，本机使用绝对 JDK 路径避免 macOS 启动器改写进程命令名。入口要求已有 JAR 和前端构建，不会隐式构建或下载；启用素材配置时，先启动下节的私有存储。在前台管理本工作区的两个子进程，依次检查数据库、API 和实际前端 `/api` 代理就绪后打印地址。默认打开 `http://127.0.0.1:4187`，只绑定回环地址；`BACKEND_URL` 只用于代理，密码不写入 `VITE_` 变量。

另一个终端可检查/停止：

```bash
node scripts/local.mjs status
node scripts/local.mjs stop
```

状态包含检查时实际的 API/代理响应，不把启动命令成功当成就绪。停止会核对 PID 指纹与工作区标签，不误停其他服务；保留数据卷，不执行 `down -v`。日志在 `.cache/local/{api,web}.log`，运行记录在 `.cache/local/runtime.json`。Ctrl+C 停止本次启动的进程；若数据库先由 `database` 命令启动，再用 `stop` 停止它。

这是依赖本机管理进程的预览，不是已部署或自动常驻的网站。现有手动业务不依赖 RabbitMQ 或 Worker 就绪；本轮已用实际停 broker 的页面流程核验。出现连接错误时先检查上述状态并保留退出日志，再用已有入口恢复；API 重启后需要重新登录。2026-12-02 的中断与恢复证据见 task.md 第 21 节，正常退出码不能单独证明是用户主动停止，早前关闭信号的发起方仍未知。

本地 profile 从 `../.env.app` 导入配置，迁移自己的 `offerflow` 库，并创建 `demo-a`、`demo-b` 两个合成账号。密码由用户从本地 `.env.app` 查阅；不打印到启动输出或网页、不自动重置已有账号。密码可显示/隐藏，复制格式仅提示、不自动 trim。健康检查显示最近完成时间，前台每分钟及重新聚焦/网络恢复/服务错误后重查。Cookie/CSRF、30 分钟内存会话与本地 HTTP 边界不变。

登录页保持直接加载，业务页面在身份确认后按路由加载；通知徽标不再连带加载通知页。页面代码加载中会播报状态，加载失败保留导航和退出入口，只在点击“重新加载此页”后刷新当前地址，不自动重试或刷新；刷新前请自行保留未提交内容。新增业务路由沿用 `App.tsx` 的模块级 `lazyPage` 声明，并放在现有登录守卫下。加载边界按账号与路径重置，不因同一路径的查询参数变化清空草稿；原有退出/换账号时清理私有缓存和表单的规则不变。

### 登录准入与代理边界

`POST /api/auth/login` 在 CSRF/旧标签页检查之后、账号查询和 bcrypt 之前进行原子准入。同一连接对端地址默认每个固定窗口最多 10 次，窗口从该来源第一次获准请求起计 1 分钟；成功、错误凭据、超长密码和依赖失败均占额度，成功登录、换账号、换 Cookie 或被拒绝的请求都不重置/延长窗口。第 11 次返回结构化 `429 LOGIN_RATE_LIMITED`、`retryable=true`、向上取整的正整数秒 `Retry-After` 和可显示的中文重试提示；凭据错误仍统一为 401。CSRF 不通过的请求仍为 403，不消耗密码认证额度。

配置为 `offerflow.auth.login-rate-limit.max-attempts/window/max-sources`，对应环境变量 `OFFERFLOW_LOGIN_MAX_ATTEMPTS`（1–1000，默认 10）、`OFFERFLOW_LOGIN_WINDOW`（1s–1h，默认 1m）、`OFFERFLOW_LOGIN_MAX_SOURCES`（1–65536，默认 4096）。非法值使启动明确失败，不静默关闭限流。来源表满时拒绝新来源并给出最早槽位过期的重试提示；不会驱逐未过期来源给攻击者刷新额度。到期记录在下一次登录准入时回收，计时使用单调时钟，不受业务测试时钟或系统时间回拨影响。

身份只取 Servlet 连接的 `remoteAddr`；不使用 `Forwarded`、`X-Forwarded-For`、`X-Real-IP` 或用户名。`server.forward-headers-strategy=none` 显式禁用转发地址改写，改成 `native`/`framework` 会拒绝启动。`server.tomcat.remoteip.remote-ip-header` 和 `protocol-header` 也必须未设置（非空会触发启动拒绝），因为 Tomcat 可通过这两个配置独立开启地址改写。当前不提供可信代理配置：反向代理/Vite 代理/NAT 后的客户端共享对端地址额度，代理必须清理客户端转发头，不能靠开启地址改写来获得独立额度。该保护是单 JVM 的有界内存状态，重启清空、多个实例不共享；不是分布式限流、账号锁定或公网防 DDoS 方案。

专用 `LoginRateLimitHttpTest` 使用随机回环端口、真实 Servlet/Spring Security/bcrypt、合成 mapper 和测试写入口，每例重建上下文、额度为 3；不连接数据库或共享展示。`LoginRateLimitWindowHttpTest` 单独使用 1 次/1 秒配置和真实计时验证 HTTP 重试恢复；`LoginRateLimiterTest` 只在组件层注入单调计数器来验证精确过期/容量/并发。既有数据库集成 profile 单独设为 1000 次/窗口，因为大量合成账号共享一个回环来源；生产默认不变，也不禁用限流。这些 HTTP/组件证据不等于浏览器或真实数据库端到端验收。

## 当前业务与边界

- 投递可创建、编辑、搜索、按阶段筛选和游标翻页。手柄拖拽与键盘可用的阶段选择器等价，失败回滚并重新同步。
- 阶段保存后同步详情版本并失效列表/详情/历史缓存，避免跨页打开旧版本；窄屏仅看板内部横向滚动，不拉宽整个页面。
- 六个阶段均允许本人手动更正；创建及实际阶段变动与历史记录同事务提交。重复选择当前阶段不制造新事件。
- 跟进日期是可选的日期标记，不会创建日程或发送提醒。轮次的预约时间从统一日历读取；取消轮次同时取消其有效预约，取消预约则保留轮次。
- 日历周视图与列表使用同一后端快照；创建、改期、取消有 owner、资源版本、每用户日历修订和事务锁保护。创建幂等，冲突不支持强制覆盖。
- 时间点 UTC 存储、IANA 时区显示；原 UTC 用户不会自动迁为上海，需在页面明确确认。DST 不存在时间拒绝，重复时间要求选择偏移。可用窗口只约束自主准备，不阻挡外部面试；已支持手动学习任务关联，尚无候选 AI 计划。
- 问题原文、原回答与来源只读保留；修订答案追加版本。可从本人投递或已结束轮次记录问题，从问题创建手动任务，不生成“标准答案”或掌握分数。
- 学习任务可编辑名称/说明、开始、完成、取消或重新开始。完成事实单独追加，可填写实际分钟数；重开不删除历史。取消任务原子释放有效预约，完成任务则不擅自修改预约。
- 总览聚合本人完整数据，不用第一页推算；按已保存时区计算今日、近期面试/笔试、到期跟进与未完成任务，数字可打开相同筛选的分页记录。主动刷新同时重读当前分组，统计/列表分别处理失败；刷新时间与区间明确，修订证据见 task.md 第 18 节。
- 新增资料版本创建新的 JD/简历快照；历史内容与引用不修改。空文本明确表示未提供，不代表 AI 分析成功。
- 面试详情中的“面试素材 / 上传”连接私有原件页面，上传、核验、失败和删除分别显示；完整字节核验后才能访问，不把原始音频核验称作转写。
- 面试详情中的“面试详情 / 提醒”可选择提前 24 小时、1 小时或关闭；默认关闭，不替旧预约自动开启。通知中心支持未读数、分页、显式已读与对应面试入口。
- 修改携带资源版本；冲突返回 409、保留输入并刷新服务端记录，不静默覆盖。关闭表单前应自行保留需要重新应用的草稿。
- 创建使用用户和操作范围内的幂等键。原内容重试返回原 id；同键改内容冲突。网络结果不确定时不要通过改内容来偷偷换键重复创建。
- 会话是单实例内存 `HttpSession`，30 分钟无操作过期；重启需重新登录，不宣称分布式会话或已完成 Redis 持久化。数据库业务数据保留。
- 第一方客户端额外发送 `X-Expected-User` 检查旧标签页账号是否变化；该值不能赋予权限。身份始终来自 Cookie 会话，所有资源 SQL 绑定该身份。
- 会话不存在/失效时仍返回 `UNAUTHENTICATED`，只有已登录为另一账号才返回 `SESSION_CHANGED`；页面分别提示重新登录或账号切换，不混淆原因。
- 登录/退出及写操作使用 CSRF。退出和换账号会取消旧请求、清理私有缓存并卸载旧表单。
- 未登录 401、归属不符或不存在 404、并发冲突 409、输入不合约 400；错误有服务器生成的 `request_id`，不返回密码、SQL 或堆栈。

健康接口仅返回基础状态，不暴露管理环境、组件详情或 Bean 列表。现在健康检查包含实际数据库连接状态，仍不表示队列、模型或未来模块已就绪。

HTTP 请求完成事件输出 JSON、服务器生成的 `request_id`、有限业务区域/方法、状态和耗时，不记录请求体、原始请求 URL、Cookie 或凭据。`offerflow.http.requests` 仅使用有限 area/method/outcome 标签；本机 JMX 的 `org.springframework.boot:type=Endpoint,name=Metrics,...` 提供指标入口，HTTP 仍只开放 health，未开启远程 JMX 监听。可用 JDK 的本地 JMX 客户端连接本工作区 API 进程读取；不存在公开 `/api/metrics` 接口。Worker 关联日志见下节，Agent 追踪与运行页仍未交付。

## 后台任务：真实队列与独立 Worker

`JobService` 在一个事务内保存输入快照、任务、阶段、首条 Outbox 和幂等记录；执行结果与下一阶段事件同事务提交。Worker 从持久记录恢复 owner，以数据库时间、租约代次、输入版本和终态检查约束发布；处理器和传输等待都在事务外。生产入口 `--worker` 运行非 Web 的 `WorkerProcess` / `RabbitJobRuntime`，使用官方客户端、持久消息、durable 拓扑与手动 ack；Web 进程不连接 broker。启用素材时注册 `asset.verify`、`asset.cleanup`、`reminder.prepare`；T-12 代码在明确启用模拟模式时另注册 `material.parse`，但它只调用 `DemoProvider`，没有真实 AI Handler 或测试传输回退。未注册步骤持久失败为 `UNSUPPORTED_STEP`，不会伪造成功。

仅首次且 `.env.jobs` 不存在时运行 `node scripts/jobs.mjs init`，生成被忽略的 `0600` 凭据文件；不覆盖现有文件。后续在工作区根目录使用：

```bash
node scripts/jobs.mjs broker
node scripts/jobs.mjs status
# 已构建当前 JAR、准备好 Java 25 环境和自有数据库后，另开终端前台运行：
node scripts/jobs.mjs worker
# 仅停止本工作区 broker，保留其数据卷：
node scripts/jobs.mjs stop-broker
```

broker 使用固定 arm64 摘要、独立项目/卷与 `127.0.0.1:56777`，不发布管理端口，缺镜像就失败，不 pull。`status` 只报告 broker，不证明 Worker 活着。Worker 的 `job_runtime_ready` 表示当次实际连接就绪；Ctrl+C 可停止该进程。连接丢失或无法确定持久化/ack 结果时显式记录并退出，修复依赖后需再次明确启动；没有 SDK/操作系统自动重启或无限重试。打包前必须停止使用该 JAR 的自有 API 和 Worker。

控制器只将**自己成功转发**的 SIGINT/SIGTERM 与对应的原生信号退出或 JVM 数值退出码 130/143 匹配；未请求的退出、转发失败和其他错误仍失败。正常退出码 0 保持成功。控制器退出成功不等于扫描已优雅结束，还需核对当次调度器停止、超时或失败日志。

每次发布用独立 channel 关联 mandatory return 与 confirm；未路由退回不能因同时收到 ack 而算成功，确认不确定可用同 event ID 重发。消费确认在数据库权威决定之后；过早投递先持久重排同 event，再 ack，不采用无限 nack/requeue。该重排保留累计次数、有限发布额度和阶段执行预算；额度耗尽进入明确 `FAILED`，只能使用下述显式恢复。非法消息进入诊断死信队列，不自动重投。单机 durable 队列不是高可用，也不保证外部副作用或成本恰好一次。

已提供受保护的 `GET /api/jobs/{id}`、`POST /api/jobs/{id}/cancel` 和 `POST /api/jobs/{id}/dispatches/{eventId}/retry`。重试体例如 `{"version":0}`，必须使用读取到的当前任务版本，沿用 Cookie、CSRF 和 `X-Expected-User`；仅允许仍有效的等待任务恢复当前已耗尽的派发。每次明确操作新增 8 次发布额度，保留原事件和累计次数，追加原子恢复审计；不重置阶段执行预算、不提前越过退避时间、不复活终态。请求成功只表示恢复排队，不表示已经发送或完成。当前没有通用创建任务的 HTTP 入口或任务运行页面。

任务日志用作用域 MDC 单一提供 `request_id/job_id/step_id/event_id`，不能再以 fluent key-value 重复写这些字段；嵌套调用、重复消息和异常路径均恢复调用者上下文。发布、可信消费与处理异常只记录错误类型等受限字段，不打印输入/输出或异常正文。真实 JSON 与子 JVM 日志已检查；这不等于已完成 Agent/provider 链路、监控面板或运行页。

## 面试提醒与站内通知

在投递详情选择某轮“面试详情 / 提醒”，勾选提前量并保存；全部取消勾选即关闭。未预约时可先保存设置，有有效预约后才建立提醒。提前 24 小时按 UTC 经过时间计算，跨夏令时不一定是前一天同一钟点，页面按账号 IANA 时区显示。

MySQL 保存业务提醒；非 Web Worker 默认启动 Quartz JDBC 扫描，每 10 秒检查一次，再经 Outbox、RabbitMQ、`reminder.prepare` 和有效完成结果物化通知。需要同时看到 `job_runtime_ready`、`reminder_scheduler_ready` 及实际扫描日志；网页健康或 broker 状态本身不是提醒就绪证明。两阶段处理不是精确到秒的闹钟，本机服务关闭时不保证准点提醒。

停机恢复只补面试开始前最近一项已到期提醒，较早项合并；面试已开始则过期，不再补发。改期、取消、完成或关闭使未生成的旧资格失效；已经生成的通知不撤回，保留原计划并标注变化。列表浏览与跳转不自动标已读；单独点击“标记已读”才持久保存首次阅读时间。首版只在站内保存，不发送邮件、短信或系统推送。

调度器关闭时先停止接收新触发、中断当前扫描并取消该扫描正在等待的 JDBC 语句，再等待调度线程和已派发扫描退出，最后关闭 JDBC JobStore；不会继续启动下一批扫描。SQL 取消只在 Worker 的当前提醒扫描作用域生效，不取消其他处理器或连接池后续借用者的语句；真实取消导致当前逐条事务回滚，独立数据库超时仍按失败报告。teardown 等待上限仍为 5 秒，超时/失败会明确记录，不能称为在途工作都完成；没有缩短生产 SQL 超时来绕开停机问题。中断后可能保留待恢复的 Quartz 占用及业务检查点，不承诺每次停止都已释放所有持久记录。依赖失败退出后需按既有入口明确恢复 Worker。没有引入操作系统自动重启、高可用承诺或对外副作用恰好一次承诺。

## 面试素材：私有原件与真实核验

在投递详情的某轮面试中打开“面试素材 / 上传”。支持 MP3/M4A/WAV、PNG/JPEG 和 PDF；上传前显示十进制大小、时长、页数和像素限制。网页可刷新重读持久状态，不显示虚构百分比。内容不合格需要换文件；依赖失败可按页面允许的动作显式重试，旧任务保留。未知存储回执只核对原件，不自动重传或覆盖。

本工作区的固定文件、基础镜像均已获准并校验；以下入口**只复用本地缓存，不下载**：

```bash
# 仅在需要重建、且固定清单与全部批准文件已在本工作区时运行：
node scripts/assets.mjs build-inspector
# 仅首次、.env.assets 不存在时运行；现有工作区不要再次初始化：
node scripts/assets.mjs init
node scripts/assets.mjs storage
node scripts/assets.mjs status
```

`.env.assets` 为 `0600` 且被忽略，不打印或提交。存储为 RustFS `1.0.7` 固定 arm64 镜像、专用卷与 `127.0.0.1:9007`，不发布 console；SDK 使用 `2.59.15` / URLConnection。离线构建校验工作区绑定的固定清单，使用签名本地 APT 源及 `--network=none --pull=false`，不在 macOS 安装媒体工具。新克隆没有这些被忽略的缓存或私有配置，不能直接把命令当作已准备环境。

配置就绪后，按上节启动 API，并在另一个设置好 Java 25 的终端运行 `node scripts/jobs.mjs worker`。API 与 Worker 都读取素材配置，但不会互相启动。当前展示启用素材、模拟解析与模拟复盘，实际 `job_runtime_ready` 为 `handler_count=6`：核验、原件清理、派生净化、模拟解析、模拟复盘和提醒准备；日志报告总数，具体名称由注册源码核对。历史版本的 2/3/4 不能作为新版就绪断言。存储状态或 Web 绿灯不证明 Worker 已运行。Worker 前台进程用所属终端 Ctrl+C 停止；不要按进程名批量停止。`node scripts/assets.mjs stop-storage` 只停本工作区存储、保留卷和屏障，不应在处理期间随意执行。展示仍使用已发布的 T-14 包；当前源码的 T-29 停机修订尚未切换到这些运行进程，历史 Quartz 错误与控制器 143 误判记录继续保留。

上传经后端有界暂存和完整 SHA-256，S3 条件创建不可复用键；浏览器没有 S3 凭据、PUT 授权或原件直链。真实 FFmpeg/Poppler 容器无网络、只读、非 root、无 DB/S3 凭据，限制 CPU/RAM/PID/临时空间/时间。核验通过后，代理每次核对完整原件字节与当前访问资格。删除立即阻止新读取，后台用永久零字节同键屏障替换活动原件，清理失败仍明确显示；不能撤回已开始的读取、已下载文件、备份或存储介质残留。

每个 run 最多三次自动尝试；显式重试新增 run，派发耗尽沿用 T-09 的同事件有限恢复。独立 Worker 每 60 秒最多扫描 25 个弃传记录，一小时窗口过期后进入清理。当前不做真实转写、OCR、内容提取、模型总结、恶意软件扫描/CDR 或高可用；不将有限格式和资源限制称作“完全安全”。

## 模拟解析：结果、有限重试与用量

进入投递详情 → 某轮“面试素材 / 上传” → 核验通过的素材 → “查看解析演示”。明确勾选模拟说明后，可选择正常结果、首次限流、用量未知的超时或无效返回。文字、时间段、页码均来自固定模拟规则，与原件内容无关，不是面试证据。只有原件的上传/核验是真实处理；不调用识别供应商，不产生真实费用。

普通配置默认关闭，`local` profile 默认开启；可在 API 与 Worker 的环境中一致设置 `OFFERFLOW_PARSING_DEMO_ENABLED=false` 关闭。不能只改一端配置或以 Web 健康替代 Worker 就绪。结果与用量保存在 MySQL，刷新不会新建任务；每轮最多三次自动尝试，显式重试新增任务，但整组共享六次调用/600 模拟额度。账号和全实例还分别受 UTC 日 1,000/10,000 额度与 200/2,000 调用限制。

已结算、处理中预留、用量未知分开显示；未知仍占额度，不假装免费。取消不发布迟到正文，也不抹去已发生的模拟用量。删除原件立即阻止新的解析读取，包括已完成正文；历史派生内容按下述双阶段流程清理，不抹去已发生的用量。上述已发布演示没有调用识别供应商；新增协议代码及其未开放边界见下节，模拟证据引用与人工纠错不是对真实转写的验证。

## DMXAPI 默认关闭适配（本机合成验证，未开放外联）

当前切片增加独立的 DMXAPI 文字复盘与音频处理选择，默认均关闭。默认关闭切片已完成冻结、自审、定向单元、独占真实底座、独立 API/Worker、受管恢复和浏览器验证，并获协调者直接复核；各批来源和原失败分别记录在 task.md §41 与 `evals/records/dmxapi-validation-v1.json`，不挪用 §39/§40 或合称一次全系统通过。后续 ENV 接线的16项 Node、17项 Java及独立打包另记于 §41.9，不能用前一版本的启动记录冒充 ENV 版启动验证。文字仅使用非流式 Chat 和本地严格校验的业务决定，不依赖原生工具/JSON Schema，不附带图片、PDF 或音频原件。音频仅接收有界 text，不编造定位或费用。

ENV 源码 `fddf679` 的最小实际启停已在自有隔离 MySQL/RabbitMQ 与合成私有配置中完成：真实启动脚本驱动已绑定来源的 JAR，API/代理健康、普通投递读取和独立 Worker 就绪均正常；两个后端子进程采用 `ENV` / `DISABLED`，环境中不携带 Key，前端不继承 DMX 变量。显式本地供应商探针请求0，作业/复盘/费用预留均为0；全部自有临时资源已清理，共享 JAR/dist 未变。这是一次启动接线检查，不是认证专项、前端验收、真实 Key 使用或收费生成，原件与执行边界见 §41.11。

文字候选 `gpt-4.1-mini` 已在一次认证模型列表查询中列出；这不证明生成权限、上游路由、适用费率或质量。音频候选 `gpt-4o-transcribe` 仍未验证。**本版本 EXTERNAL 始终不具备发送准入**：缺少精确模型的真实费率、收费上界及音频用量契约，设置模式、模型、预算、读取许可或勾选页面同意均不能解锁。不会调用 DMX 的免费计数接口，不假设它存在或免费。

2026-12-06 另完成固定 `qwen-plus` 的有限文字预检准备，不修改应用模型默认值或启用生产通道。`node scripts/dmx-text-preflight.mjs describe` 只显示两条合成消息及固定参数，不读 Key、不外发；只允许固定 Chat Completions 端点、单候选、非流式、最多128输出 tokens，显式关闭 thinking/search。准备交付已获协调者直接交接复核，离线结果及接受边界见 task.md §45；这不是实际调用准入。实际执行仍须逐次审查源码、请求、前次回执和账号收费硬界；原总3次/CNY10台账缺失时拒绝运行，不自动重建、重试或退还失败名额。**当前没有真实执行批准，生成仍为0；公示价卡或密钥总额度都不等于账号适用费率和硬收费上界。**

| 非敏感环境变量 | 当前用途 |
|---|---|
| `OFFERFLOW_DMXAPI_MODE`、`OFFERFLOW_DMXAPI_ENDPOINT` | 默认 `DISABLED` / `https://www.dmxapi.cn/v1`；仅明确的 `http://127.0.0.1:非特权端口/v1` 可用于 LOOPBACK 合成验证，拒绝任意端点和重定向 |
| `OFFERFLOW_DMXAPI_REVIEW_ENABLED`、`OFFERFLOW_DMXAPI_AUDIO_ENABLED` | 两个独立开关，默认 false；不能启用未核实的外部契约 |
| `OFFERFLOW_DMXAPI_REVIEW_MODEL`、`OFFERFLOW_DMXAPI_AUDIO_MODEL` | 默认空；本机夹具显式配置候选名称并由协议桩回显，不证明账号可用性或真实模型能力 |
| `OFFERFLOW_DMXAPI_FIXTURE_*` | 明确命名的本机合成价格/上界；不是人民币真实报价、可证明的外部 token 上界或音频分钟费率 |
| `OFFERFLOW_DMXAPI_REQUEST_BUDGET_MICROS`、`OFFERFLOW_DMXAPI_OWNER_DAILY_BUDGET_MICROS`、`OFFERFLOW_DMXAPI_GLOBAL_DAILY_BUDGET_MICROS` | 默认零，CNY 整数微元；不与 USD 换算、相加或覆盖旧账本 |
| `OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE` | 明确选择 `ENV` 或 `KEYCHAIN`，默认 `KEYCHAIN` 保留原行为；两条路径之间不静默回退 |
| `OFFERFLOW_DMXAPI_KEYCHAIN_READ_APPROVED` | 默认 false；只是后端入口的附加读取门禁，不是实际授权，也不能解除 EXTERNAL 未就绪状态 |

开发时可将敏感的 `OFFERFLOW_DMXAPI_API_KEY` 存在已有的根目录 `.env.app`，不必使用钥匙串。文件必须是本用户拥有、未被跟踪且被 Git 忽略的 `0600` 普通文件；不要把它放进备份/交接包，不要 `source .env.app`，不要填到聊天、命令参数、前端 `.env` 或 `VITE_*` 中。

在自己的本机终端运行以下命令，按提示粘贴 **DMX API Key**（无回显），再按 Enter；这里不要输入 Mac 登录密码：

```bash
node scripts/dmx-credentials.mjs set-key
node scripts/dmx-credentials.mjs status
```

`set-key` 只新增/填充专用 Key 并明确选择 `ENV`，原数据库等其他行保持不变，权限仍为 `0600`。已有非空 Key 不显示、不自动覆盖；文件在输入期间被修改会明确拒绝覆盖。输入要求 8–4096 个 token 字符（字母、数字及 `._~+/=-`），不 trim、不剥引号，不接受多行。Ctrl-C/EOF 取消时不保存；`status` 只返回是否存在、格式是否有效和非敏感来源，不返回值或摘要。两条命令都不启动服务、不验证账号、不请求供应商。

本地 API 与独立 Worker 复用 `parseConfig` 的私有配置路径，只有明确 `EXTERNAL` + `ENV` 时才向后端子进程传递该 Key；前端预览子进程会移除继承的 DMX 变量。不要把 `.env.app` 加入前端构建环境。后端凭据不进入配置 record、能力 DTO、策略身份或日志；真正使用时缺失/非法值明确拒绝，无供应商/凭据回退。`DISABLED`、`LOOPBACK`、能力查询及当前仍未准入的 `EXTERNAL` 均不会调用真实凭据读取器。

可选的 `KEYCHAIN` 路径仍只查询 macOS service `OfferFlow-DMXAPI`、账户 `offerflow`，保留独立读取许可和生产 5 秒上限。保存任何一种凭据都不解除外联、预算或恢复停发门禁。后续独立 ENV Bearer 模型列表查询已返回200，先前 raw Authorization 的401仍作为独立失败记录保留，不倒推唯一根因。只读元数据预检与收费生成必须分别按已明确的范围执行；填写凭据命令本身不发送请求。

V18 只扩展明确的 DMX/CNY/版本组合，不改 V17。真实受管恢复先重放删除记录、确认净化，再 READY 和启动正常 API/Worker。备份之后的两币种费用仍会随业务库回滚；本修订没有补齐它们，而是持续阻断新的发送，历史数额不冒充可用余额。原意图回读实测零新任务/费用/协议流量，合法已有计划仍可明确审核、提交和刷新，已删除来源继续404。不能靠换供应商、币种、Key、日期或重新同意解除恢复门禁；实际模式重启是 DISABLED/LOOPBACK，跨日/EXTERNAL 仅为服务注入边界，没有外联。

本片私有原件位于 `.cache/verification/dmxapi-2026-12-04/`，交接包见本会话 `files/offerflow-dmxapi-2026-12-04/`。保留15批结果，包括原编译、oracle、助手失败及视觉复查后的修正；最终 `dmx-runtime-v5` 使用明确 UTF-8 的数据库诊断和列字节摘要核验。所有临时服务已停止，原共享展示未切换。复验需要新的标签、独占资源和匹配源码/助手的自审记录，不覆盖原输出，也不隐式下载安装。

## 默认关闭的协议适配器（未发布）

新增代码使用现有 Java HTTP/Jackson，无新 SDK、隐式下载、自动供应商回退或 Spring AI。新表单仍默认确定性模拟；配置允许协议模式时，必须另行选择并确认页面显示的模式/策略身份。能力变化会清除旧勾选；服务端在新建和需再次同意的续接时重新核对，旧本机同意不能升级为外部调用。同键旧意图重放仍返回原运行，不创建新任务。API 与独立 Worker 必须使用相同配置。

配置键来自 `server/src/main/resources/application.properties`；下表是能力说明，**不是外联启用许可或可直接照抄的供应商价格**：

| 环境变量 | 含义与边界 |
|---|---|
| `OFFERFLOW_OPENAI_MODE` | 默认 `DISABLED`；离线验收仅使用 `LOOPBACK`。`EXTERNAL` 仍须单独审批 |
| `OFFERFLOW_OPENAI_ENDPOINT`、`OFFERFLOW_OPENAI_API_KEY` | 回环仅允许显式非特权端口的 `http://127.0.0.1:端口/v1`；外部仅允许官方 HTTPS 端点。密钥只留服务端私有配置，不进入前端、日志或仓库 |
| `OFFERFLOW_OPENAI_TRANSCRIPTION_MODEL`、`OFFERFLOW_OPENAI_RESPONSE_MODEL` | 当前音频契约限 `gpt-transcribe`；Responses 模型须显式配置。字符串校验不是供应商工具/视觉/PDF能力已经验证 |
| `OFFERFLOW_OPENAI_PRICE_LABEL` | 必须显式提供非空价格版本说明，建议包含日期；服务不会查价、推断价格或把未知价格当免费 |
| `OFFERFLOW_OPENAI_AUDIO_MINUTE_MICROS`、`OFFERFLOW_OPENAI_INPUT_MILLION_MICROS`、`OFFERFLOW_OPENAI_CACHED_INPUT_MILLION_MICROS`、`OFFERFLOW_OPENAI_OUTPUT_MILLION_MICROS` | 整数微美元，分别按分钟或百万 token；缓存输入价格可缺省，但遇到非零缓存用量时保留 UNKNOWN，不按普通输入价格充当实际账单 |
| `OFFERFLOW_OPENAI_MAX_INPUT_TOKENS`、`OFFERFLOW_OPENAI_MAX_OUTPUT_TOKENS` | 默认 16384/2048；配置上界 128000/8192；输入免费计数后仍在生成前检查 |
| `OFFERFLOW_OPENAI_REQUEST_BUDGET_MICROS`、`OFFERFLOW_OPENAI_OWNER_DAILY_BUDGET_MICROS`、`OFFERFLOW_OPENAI_GLOBAL_DAILY_BUDGET_MICROS` | 本组、账号 UTC 日与实例 UTC 日预算；默认零，启用前必须明确配置并能预留一次有界调用 |
| `OFFERFLOW_OPENAI_EXTERNAL_CALLS_APPROVED`、`OFFERFLOW_OPENAI_APPROVAL_REFERENCE`、`OFFERFLOW_OPENAI_DATA_REGION` | 外部模式额外要求批准标记、批准引用及地域声明。声明字符串不是供应商地域/留存保证，也不能代替真实资料与费用批准 |

上传核验上限与协议上限不同。协议音频最多 25 MB/60 分钟，图片与 PDF 各最多 10 MB，PDF 最多 20 页；复盘最多四张已核验图片、合计 20 MB。每次请求最多 30 MB、响应 262144 字节、逻辑调用 25 秒；原件须再次通过 owner、版本、完整长度与 SHA 核对。不使用文件 URL/Files API，不伪造录音时间、页码、图片区域或说话人；无可信定位的正文明确标注不可定位。

费用按冻结费率和有效用量估算，不是供应商账单。免费的 `/responses/input_tokens` 阶段失败且生成尚未发送时结算零、释放费用预留，但不返还尝试次数；生成已经发送后回执不明仍保留 UNKNOWN。缓存用量/价格缺失、取消、重试和迟到回执不能清零已有费用。协议结果与费用状态分别呈现，不能把“有正文”解释为已知免费。

**恢复后的费用准入修订已通过有界本机验证和直接复核，尚未发布（task.md §40）。** 真实受管恢复确认业务 SQL 会回滚备份之后的已知/UNKNOWN 用量；修复没有重建这些丢失费用。独立 journal 的恢复代次大于零时持续阻断新的 USD 协议意图与发送，能力接口返回 `usage_reconciliation_required=true`，页面明确账本不完整；历史差额不能当可用付费额度。跨 UTC 日、重启、切换模式/密钥或重新勾同意不解除；当前没有可信对账或解锁功能，不能通过清零或重新初始化绕过。原已完成意图的幂等回读实测零新任务/费用/协议流量，保留有效报告的人工计划审核/提交仍可用；部署禁用、来源、版本与确认约束仍保留。真实重启验证为 DISABLED/LOOPBACK，跨日/EXTERNAL为独立服务注入边界，并未外联。

复盘沿原运行、只读工具、版本化引用和明确审核流程生成报告/计划草稿；它不能直接创建正式任务、日程或提醒。删除阻断新读取/发布并清理私有协议检查点，已发生的用量保留；无法撤回已发送到供应商或用户已保存的副本。本片只验证合成输入与回环协议，真实服务、识别/模型质量、费用对账和地域保证均未验证。

原始助手及各版本输出随本会话 `files/offerflow-openai-offline-2026-12-04/` 封存，不是已安装的公共命令。离线复验需保留既有本地依赖、准备新的专用资源/标签，并先建立匹配当前 HEAD、源码和助手摘要的自审记录；不能覆盖以下已封存输出：

```bash
node .cache/verification/openai-2026-12-04/run-check.mjs java-unit <新标签-vN>
node .cache/verification/openai-2026-12-04/run-check.mjs web <新标签-vN>
node .cache/verification/openai-2026-12-04/run-check.mjs build <新构建标签-vN>
node .cache/verification/openai-2026-12-04/run-it.mjs pipeline <新标签-vN> <新构建标签-vN>
node .cache/verification/openai-2026-12-04/run-it.mjs migration <新标签-vN> <新构建标签-vN>
node .cache/verification/openai-2026-12-04/run-it.mjs browser <新标签-vN> <新构建标签-vN>
```

这些入口不安装依赖或拉取镜像；缺失资源仍需另行同意。上述协议验证批次的临时 API/Worker/Chrome/代理已停止，原 4187/8087 展示及其 JAR/dist 未替换，该批截图里的随机端口不是持续预览地址；后续单独保留的本机候选见本文开头及 task.md §43。

## 版本化证据与人工纠错

进入某轮面试的证据页面，选择已核验原件及有效完成的解析，明确确认模拟说明后“采用为当前模拟证据”。读取不会自动创建证据。可逐片编辑文字或标记无法确认，填写原因后“保存为新版本”；旧正文和片段身份保留，不覆盖历史。当前面试内可按关键词查找当前有效版本。

引用绑定片段和确切版本。已知存在新版时，迟到旧响应不能把旧版标成当前；并发冲突或服务错误保留草稿，不自动重基。错误片段链接明确拒绝，不悄悄展示其他片段或整篇正文。删除原件后，当前、历史、精确引用和搜索均不可继续读取该正文，全部证据版本进入派生清理。人工编辑保留原处理版本和模拟属性：已发布演示为 `demo-v1`，新回环协议为 `openai-file-v1` 且仍标模拟，不能通过编辑制造真实来源或可用时间/区域定位。

当前未发布源码另提供原件与证据并列工作台：明确载入并校验原件字节后可回听、看原图，或在新标签页打开原生 PDF。页面不会自动取原件或播放，也不会按模拟时间戳跳转。关闭、离页、身份变化及本标签页相关删除会回收本页预览；已打开的其他标签页或已保存副本不能撤回。1280/390/320 的真实布局、键盘与原生解码证据见 task.md §34。

## 模拟复盘与双阶段删除

从投递详情的对应面试进入复盘列表，明确选择当前 JD/简历、素材及证据版本、必需输入与目标，再确认模拟说明。缺少必需来源会等待补充，不缩减范围冒充成功。页面读取持久运行、过程和报告，支持明确的补充/取消/重试；只读候选时间不写正式任务、日程或提醒。

模拟复盘默认关闭；需在 API 与独立 Worker 两端一致设置 `OFFERFLOW_AGENTS_DEMO_ENABLED=true`。§30 的旧 4187/8087 共享展示只通过启动环境开启，没有修改私有配置，其能力接口为 `DETERMINISTIC_JAVA_STUB`、`spring_ai_integrated=false`。§43 独立候选的框架标志为 true，真实供应商仍关闭；所选模拟路径仍是本地 Java 规则，不会调用已接线的 Spring AI/DMX 通道。两者均不代表真实模型或图像识别质量。

删除素材立即关闭新读取并失效关联运行；后台先完成原件空屏障，再清除解析/证据与关联复盘的私有正文。页面只有在派生净化与最终检查点一致后才显示全部完成，失败和待确认不能当成功。清理本账号对应正文缓存与挂载视图，不抹去实际调用账本/未知用量，也不能撤回已开始的读取、已下载副本、在途临时副本、备份或供应商副本。恢复后的删除重放见下文受管恢复的有界源码验证；计划/正式资源清理的新组合证据见下段，当前展示仍是旧包。

当前未发布源码另包含计划审核与生成资源清理：删除预览列出计划、任务、日程及后来编辑的文字/完成事实保留数；预览不是事务锁定范围。确认时服务端重新检查，只净化未被改写的生成字段，保留用户改写、完成事实、已读回执与用量审计。删除不是取消正式任务/预约；相应提醒资格关闭。当前标签页收到删除/清理命令成功回执后，相关计划、学习、日历、提醒和通知视图重新读取，未保存草稿关闭；不清除独立问题记录。真实新包组合及同 document/QueryClient 暖缓存验证见 task.md §34；这不是跨标签页/设备广播，也不能撤回已开始读取的原件，仍未替换展示。

## 先审查，再逐单元验证

代码与测试先按 `task.md` 完成审查和阻塞修复，再执行下列命令。修改代码或断言后先复查。没有部署可信 CI 审批门控，不把一行可修改 Markdown 当作独立审批。

前端单元（受控 API 替身，不连接真实后端）：

```bash
npm --prefix web run test:unit -- src/components/BackendHealth.test.tsx \
  src/api/client.test.ts src/features/BusinessFlows.test.tsx \
  src/features/calendar/time.test.ts src/features/calendar/CalendarFlows.test.tsx \
  src/features/learning/LearningFlows.test.tsx src/features/OverviewPage.test.tsx \
  src/features/assets/InterviewAssets.test.tsx src/features/notifications/NotificationFlows.test.tsx \
  src/features/parsing/MaterialParsing.test.tsx \
  src/features/evidence/InterviewEvidence.test.tsx \
  src/api/analyses.test.ts src/api/analysisStream.test.ts src/api/plans.test.ts \
  src/features/analyses/AnalysisFlows.test.tsx src/features/plans/PlanFlows.test.tsx src/App.test.tsx
node --test scripts/local.test.mjs scripts/jobs.test.mjs
```

后端单元（不启动 Spring/数据库）：

```bash
# 在 server/ 并准备好 Maven 环境后
./mvnw --offline --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" \
  test
```

真实数据库集成必须使用本工作区专用容器内的 `offerflow_test`。`OFFERFLOW_TEST_DB_URL` 必须显式配置，不再回退到原演示端口。先使用上述 `database` / `test-database` 入口；不能指向日常库。

通过单元门控后，在 `server/` 运行：

```bash
./mvnw --offline --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" verify
```

Surefire 负责 `*Test`，Failsafe 默认排除 `RabbitBrokerIT`、`AssetStorageIT`、`ReminderDeliveryIT`、`ParsingCoreIT`、`ParsingMigrationIT`、`ParsingDeliveryIT` 和 `EvidenceMigrationIT`；这些需要显式选择和各自独立的环境，没有执行不计通过。普通 MySQL 集成不要求 broker；真实 broker 套件使用另一个预先准备的 `offerflow_jobs_test_*` 合成库，不能指向日常库或普通集成库。集成验证实际 HTTP、owner/CSRF/CAS、并发与回滚；升级核对旧数据、历史派发状态及已应用校验和。HTTP 测试显式启用与生产相同的 JMX。不会自动拉取 Testcontainers/Ryuk。

broker 套件需将私有 `.env.jobs` 中的 `OFFERFLOW_RABBIT_*` 值安全传入进程环境，并指定 `OFFERFLOW_TEST_DB_URL`、`OFFERFLOW_TEST_WORKSPACE_ID` 和 `OFFERFLOW_TEST_RABBIT_CONTAINER`。测试会核对工作区/Compose 归属，且会停止/重启该专用 broker；不能连接其他环境。编译及单元通过后运行：

```bash
./mvnw --offline --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" -Dit.test=RabbitBrokerIT \
  failsafe:integration-test failsafe:verify
```

实际环境与最小定向命令见 task.md 第 22 节；显式套件本轮实际执行 12 项，没有用默认排除冒充通过。两种 Failsafe 定向命令都不重新打包，可保持网页运行；`verify`/`package` 则必须先停使用该 JAR 的自有进程，完成后再恢复预览。

T-10 的 `AssetStorageIT` 需要真实私有存储、固定 Inspector、RabbitMQ 和专用合成 schema/bucket/队列/spool，必须显式选择；会对该存储容器做停启实验，不能在别人上传时随意重跑。第 25 节给出本工作区执行器与源码绑定：先定向单元，再生命周期/升级，再真实套件，最后真实 Chrome。仅使用合成素材，没有外发个人资料或模型调用。

T-11 的 `ReminderDeliveryIT` 显式使用新建 `offerflow_upgrade_reminderlive_<12位十六进制>` 库、随机队列和生产子 JVM；`OFFERFLOW_ASSETS_ENABLED=false` 隔离素材。该套件不停止共享 broker，而只删除自己的随机队列注入依赖故障。第 26 节列出本工作区命令和各层证据；关闭 Quartz 的三个显式扫描 case 不能算自动调度验收，其余五次执行默认开启真实 JDBC 调度。

T-12 的 `ParsingCoreIT`/`ParsingMigrationIT` 使用新的 `offerflow_upgrade_parsingcore_*` 库；核心中的媒体事实 fixture 不冒充真实文件核验。`ParsingDeliveryIT` 另用 `offerflow_upgrade_parsinglive_*` 库、独立 bucket/队列/spool，真正上传并核验合成 WAV/PNG/PDF，再经生产 Worker 调用明确模拟的 Provider。它只停止自己创建的子进程，不停共享 broker/存储。命令、失败原始记录、时间加速与浏览器正常退避的区别见第 27 节。

T-13 继续用独占的 `ParsingCoreIT`/`ParsingDeliveryIT`，并显式运行 `EvidenceMigrationIT` 的 V10→V11 升级。真实 Chrome 另外使用新 schema/bucket/路由与 4197/8097，不写入展示数据。首屏图谱来自实际 CDP 响应体：本版完整登录 JS 为 451,308 decoded bytes，登录前认证业务路由 chunk 为 0；不是压缩传输量、时延或其他版本的比较成绩。14 个旧/新路由与显式加载失败恢复的结果见第 28 节。

报告分别在 `server/target/surefire-reports/`、`server/target/failsafe-reports/`；前端构建在 `web/dist/`。实际执行结果、审查摘要及浏览器证据统一登记在 `task.md`，这些命令本身不是通过证据。

### 本批可复验记录

`.cache/verification/calendar/` 保留历轮日志、真实 Chrome PNG、含提交与脚本哈希的结果 JSON，以及本地 `browser-check.mjs` / `lifecycle-check.mjs` 验收辅助脚本。它们是此工作区的实验产物，不是已接入 CI 的通用套件；新克隆不会自带被忽略的 `.cache/`。前者使用现有 Chrome、专用端口与随机合成账号，后者会停止/重启本工作区服务并核对数据哈希，不能在别人使用此预览时无提示运行。均不安装依赖或拉取镜像。

第一批历史验收为前端 39、后端 33 个单元；日历全量 54 个真实集成用例在 `d471793` 通过，随后认证提示修订在 `e37b5f0` 对其两个相关 HTTP 场景定向复验；不把复验重复算为新增用例。另有 4 个脚本单元、4 组真实启停实验和 14 组浏览器实验。真实窄视口为 390/320 CSS 像素，不等于实体手机兼容性认证；没有测量 30 分钟自然过期或实际 JDK 21 运行时。

交接后另修正共享提示文字的实际对比度：受影响的登录、表单与日历底色均重测，最低值从 2.8368077144297166:1 提升为 4.9697958475563535:1；源修订 `9b1b1da`、前后颜色/透明度、窄屏截图和限定范围见 task.md 第 15 节。这不是新增单元测试数量或全站无障碍认证。

第二批证据在 `.cache/verification/learning/`，包括逐轮失败/修复、最终 48/47 个单元和 67 个集成执行、V4 升级报告、11 组浏览器实验、18 张最终截图及真实请求/日志关联探针。浏览器服务错误场景为明确标记的 CDP 合成 503，不冒充真实数据库故障；另有实际 API 日志哨兵与本机 JMX 检查。两端构建通过，前端入口 535.65 kB（gzip 160.67 kB）的分包提示保留，未将其当成性能达标成绩。源码、断言与产物哈希见第 16 节及本地记录。

随后单独补强原始会话 Cookie 重放：独立无 Cookie store 的客户端验证登录轮换/注销后的读取拒绝，匹配有效 CSRF 的匿名续接写入仍为未认证，当前会话正向写入正常。没有用一次缺 CSRF 的 403 冒充会话失效证据。自审、真实失败修订和认证 3 个单元/1 个扩展 HTTP 场景结果见 task.md 第 17 节；没有据此宣称额外执行系统注册表。

## 受管离线备份与删除重放（本机有界验证，未切换展示）

`dec3b27` 已完成冻结、自审、37 项受影响单元、4 项 journal 与 1 项迁移前门禁集成，以及真实 API/Worker/MySQL/S3 的 20 项命名恢复断言；主要证据已获协调者直接复核。代理命令终止的补充修订 `2f34b9a` 已通过 28 项脚本用例与有界真实容器复验，待协调者复核；尚未切换展示，不是完整 T-29 或全平台验收。四轮实际恢复与后续代理生命周期的独立结果见 `task.md` 第 35 节。受管模式需 V16 绑定和**不随应用 SQL 备份回退的最新独立 journal schema**；未配置的旧开发实例仅兼容原行为，会明确记录 `recovery_unmanaged`，不能称为可安全恢复。绑定后丢失配置、记录或水位不匹配会拒绝正常 API/Worker；运行中的恢复门禁返回 503 `RECOVERY_REQUIRED`，不是密码错误。

只对自己明确拥有的实例操作，先停止该实例的 API、Worker 和所有数据库客户端；本工具不自动停服务，也不支持热备份/热恢复。默认使用本工作区已有私有配置、容器和构建：

```bash
node scripts/recovery.mjs initialize
node scripts/recovery.mjs status
node scripts/recovery.mjs backup
node scripts/recovery.mjs restore <backup-uuid>
# 已隔离恢复失败后，按原 operation 接续；不重新导入已通过对象阶段的数据库。
node scripts/recovery.mjs resume
# 仅在明确修复原因后，为耗尽的清理任务授予一次新的有限 run。
node scripts/recovery.mjs retry-cleanup
```

`--config <本工作区0600完整配置>` 和 `--jar <本工作区已审查JAR>` 可选择独立实验实例，不覆写共享 `.env.*` 或 `server/target`。`initialize` 保存迁移前原始 SQL、建立全新独立 journal 和随机专用管理账号；仅新管理账号获得全局 `PROCESS`，普通应用账号只获得该 journal 的必要表权限。命令自身仍检查完整连接可见性，不把部分可见的零当全体静默；迁移在此检查之后显式执行。默认生成的 `.env.recovery` 为 0600、gitignored，日常启动入口只转交 journal 名，不转交管理密码，并拒绝旧的无门禁 JAR。首次初始化中断可能留下未完成的专用账号/schema，应检查私有 provisioning 记录，不自动接管或覆盖已有资源。

备份保存私有 SQL、对应原件清单及独立登记摘要；原件只在同一个私有对象存储内复制，进程以有界流核对实际字节，不把原件写到备份目录。恢复先持久隔离，再校验独立登记和迁移摘要、导入、还原仍有效的原件，最后用真实 `asset.cleanup`/`asset.purge` 重放全部删除记录；备份中不存在的后来已删素材也必须重建永久空屏障。保留原删除请求时间、最小用量/游标审计及既定手工改写/完成事实，不伪造被恢复时间点之后的业务结果。当前检索是 MySQL 中的真实证据查询，不宣称重建尚不存在的外部向量索引。

失败不自动启动业务进程。仅未开始导入的 `BACKUP` 可以 `abort-backup <operation-uuid>`；`RESTORING` 没有强制开放命令。本地子进程须退出且输出流关闭后才完成；`docker exec` 客户端关闭不代表容器内命令停止。管理 SQL、导出和导入先持久保存容器 ID、内核启动身份、容器内 PID/启动时刻，再明确放行输入；实际进程退出也须核对。超时/中断后若仍运行、无法读取或身份不完整，保留 `command.lock` 及私有 `command.lock.container`，不强停容器、不释放互斥。`unlock` 须确认原控制器已退出，并核对保留的真实容器进程已结束；未知身份不能自动解锁。不要仅凭客户端 PID 消失手工删锁。每个 JVM 阶段有五分钟上限，SQL/命令输出限 64 MiB；完整私有诊断在 `.cache/recovery/<database>/logs/`，不能上传其中的凭据或业务正文。

这是同机、同存储的有界回退工具，**不是离站容灾或高可用**。journal 必须保持最新，不能随整个 MySQL 卷一起回退；程序不检测应用库与 journal 同时一致回滚。对象备份和迁移前原始 SQL 不自动过期，不等于删除页面的即时物理擦除；保留周期、离站副本和公网运维仍须单独确认。恢复只接纳受管登记、同一实例及相同迁移集合的快照，不自动接纳历史未受管备份或清空/重建业务库。

## 离线评测基础

使用现有 Node，无安装、网络或模型调用：

```bash
node evals/cli.mjs validate
node --test --test-reporter=tap evals/foundation.test.mjs evals/runner.test.mjs evals/review-binding.test.mjs
```

基础部分的 14 个回归保留在当前 40 个自测中；`validate` 校验 8 条历史合成文本样例、80 个全部 `not_run` 的设计以及 17 条设计链接，不执行应用测试。实际应用结果由 `calendar-rules-unit` 和 `parsing-budget-unit` 两套受信配方分别生成，命令和新输出目录要求见 `evals/README.md`；不能与框架自测、其他日历验收或尚未采集的 40 个模型质量场景混计。

需要准备新实验时，按 `evals/README.md` 使用新的输出目录。输入只由允许字段构造，控制状态与 gold 分开；API 准备要求原始、未改动的加载结果，合法内容修改也必须保存到新的本地输入文件并重新加载。记录的来源哈希和输出对应同一快照，不把“来源文件”当成任意内存修改的证明。文件分目录/0600 不等于模型进程已被操作系统隔离，完整 T-23、T-25/T-26 及模型评测仍未完成。

## 发布边界

远端为 `https://github.com/Lily-yang3/OfferFlow.git`；当前连接账号没有推送权限，只在本地开发。未推送代码、部署或选定开源许可。本地账号、数据库迁移权限及内存会话不是生产安全方案；公网启用前仍须完成限流、部署、数据授权与保留政策等门控。
