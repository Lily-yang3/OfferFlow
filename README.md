# OfferFlow

面向应届生的全栈求职管理与面试成长应用。目标是打通投递、日程、多模态面试复盘、学习计划和人工确认，而不是只有一个聊天接口。

**当前已验收：T-01–T-07 的现有手动业务与 T-08 的 M1 HTTP 基础；T-09 仅完成离线可靠性切片。** 投递、日历、问题与答案修订、学习任务和完整数据总览可在本机连贯使用。[task.md](task.md) 第 12–16 节保留手动业务验收，第 20 节记录后台任务核心的专项自审、失败修复与真实数据库证据。真实 RabbitMQ/生产 Worker 接线、提醒发送、上传、Agent、模型质量评测和线上部署尚未完成；没有启用收费模型或真实个人资料，不把本地基础交付称为完整智能平台。

另已并入 **T-23 离线评测基础**，仅覆盖契约校验和合成输入准备，不是系统或模型质量评测完成；整合记录见 task.md 第 14 节。

第二批源码验收点为 `d883e8a`：前端 48、后端 47 个单元及 67 个真实 HTTP/MySQL/升级执行全部通过；真实 Chrome 完成 11 组流程、18 张截图。本批未修改 `evals/`，这些数量不代表其 80 个系统设计或 40 个模型质量场景已经执行。

**当前 Java 基线：开发、编译目标和运行统一为 Java 25。** 2026-12-02 按用户决定替代原 Java 21 目标；旧记录中 JDK 25 / release 21、class major 65 和未测真实 Java 21 的事实保留，但 Java 21 不再是当前发布门禁。迁移与验证记录见 task.md 第 19 节；该迁移本身没有验收 T-09，后续专项结果单独见第 20 节。

迁移验证源码为 `5000417`：6 个脚本单元、62 个后端单元、89 个真实 HTTP/MySQL/升级/子 JVM 执行通过；实际编译 release 25，打包 JAR 的 121 个自有应用类全部 major 69、minor 0。Oracle JDK 25.0.4 上恢复预览后完成 8 组真实 Chrome 检查，原有业务数据摘要一致。继承测试编译错误及浏览器辅助脚本错误的失败、修正和复查记录均保留，不把本轮兼容验证当作 T-09 或真实 broker 验收。

T-09 离线切片验证源码为 `b411ffd`：20 个任务单元执行、44 个真实 MySQL/HTTP/升级执行通过，包含 6 个真实子 JVM 的恢复实验。已修复发布额度耗尽后无法恢复，以及结构化任务日志因重复字段丢失的问题。新 JAR 的 122 个自有类仍全部为 major 69；自有预览恢复，原有 19 张业务表的 216 条记录与已应用迁移校验和不变。发布确认是明确标注的测试边界，不是真实 broker 证据；官方客户端约 3.89 MB 和 RabbitMQ 镜像约 134 MB 两个下载批次均未批准、未下载。

## 文档与目录

| 路径 | 用途 |
|---|---|
| [prd.md](prd.md)、[design.md](design.md)、[task.md](task.md) | 需求、设计、任务与真实验收记录 |
| `api/openapi.yaml` | 投递、日历、学习、总览与任务元数据/受控恢复 API；生成 `web/src/api/schema.d.ts` |
| `web/` | React、TypeScript、React Router、TanStack Query、RHF/Zod |
| `server/` | Java 25 开发/编译/运行、Spring Boot、Security、MyBatis-Plus、Flyway |
| `compose.yaml` | 独立、固定摘要的 MySQL 8.4 LTS，仅绑定本机 |
| `scripts/init-local.mjs` | 一次性生成本地密码；不覆盖现有凭据 |
| `scripts/local.mjs` | 本工作区专用的数据库、启动、状态和停止入口，不下载或清库 |
| [evals/README.md](evals/README.md) | Node 内建模块实现的离线校验、input/control/gold 准备、历史记录与复跑说明 |
| `.cache/` | 本地依赖、日志和验证输出，不纳入 Git |

精确版本以锁文件和 POM 为准。Spring Boot `4.1.2`、Maven `3.10.1`、MyBatis-Plus `3.5.18`；JUnit 随 Boot BOM 管理。`openapi-typescript@7.13.0` 的 peer 依赖要求 TypeScript 5，因此编译器固定为 `5.9.3`，不使用 `--force` 或 `--legacy-peer-deps` 绕过冲突。

## 本地准备

所有命令在**当前隔离工作区**执行，不进入主工作副本或移动硬盘目录。本批已机械承接 69 个工程文件，复用独立复制的已有 Node/Maven 依赖。Node、npm、JDK 和 Docker 使用本机现有安装。后端要求 **JDK 25 编译，Java 25 运行，Maven release 25**；本机复用已安装的 Oracle JDK 25.0.4，不下载 Java 21，不承诺其他 Java 大版本兼容。

首次安装会下载依赖。当前批准范围包含 M0 基础依赖和 T-02–T-04 的 MySQL/业务依赖；新增镜像、浏览器、模型、数据集和全局工具仍需单独确认。不要把此 README 的命令示例理解为新的下载授权。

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

生产与测试代码先按第 13 节固定版本并审查，再进行单元/构建/联调。若本工作区预览正在使用目标 JAR，先在根目录运行 `node scripts/local.mjs stop`，保留数据后再打包；`verify` 同样包含打包，不能覆盖仍在运行的 JAR。在 `server/` 准备好缓存路径与实际 `JAVA_HOME` 后：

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

启动入口先用有界版本检查确认所选 Java 为 25；非 25、缺失或不可识别时，在创建运行记录或启动数据库/服务前明确失败。它要求已有 JAR 和前端构建，不会隐式构建或下载。在前台管理本工作区的两个子进程，依次检查数据库、API 和实际前端 `/api` 代理就绪后打印地址。默认打开 `http://127.0.0.1:4187`，只绑定回环地址；`BACKEND_URL` 只用于代理，密码不写入 `VITE_` 变量。

另一个终端可检查/停止：

```bash
node scripts/local.mjs status
node scripts/local.mjs stop
```

状态包含检查时实际的 API/代理响应，不把启动命令成功当成就绪。停止会核对 PID 指纹与工作区标签，不误停其他服务；保留数据卷，不执行 `down -v`。日志在 `.cache/local/{api,web}.log`，运行记录在 `.cache/local/runtime.json`。Ctrl+C 停止本次启动的进程；若数据库先由 `database` 命令启动，再用 `stop` 停止它。

这是依赖本机管理进程的预览，不是已部署或自动常驻的网站。现有手动业务不依赖尚未接入的 RabbitMQ；等待新下载批准不影响它的启动资格。出现连接错误时先检查上述状态并保留退出日志，再用已有入口恢复；服务重启后需要重新登录。2026-12-02 的中断与恢复证据见 task.md 第 21 节，正常退出码不能单独证明是用户主动停止。

本地 profile 从 `../.env.app` 导入配置，迁移自己的 `offerflow` 库，并创建 `demo-a`、`demo-b` 两个合成账号。密码由用户从本地 `.env.app` 查阅；不打印到启动输出或网页、不自动重置已有账号。密码可显示/隐藏，复制格式仅提示、不自动 trim。健康检查显示最近完成时间，前台每分钟及重新聚焦/网络恢复/服务错误后重查。Cookie/CSRF、30 分钟内存会话与本地 HTTP 边界不变。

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
- 修改携带资源版本；冲突返回 409、保留输入并刷新服务端记录，不静默覆盖。关闭表单前应自行保留需要重新应用的草稿。
- 创建使用用户和操作范围内的幂等键。原内容重试返回原 id；同键改内容冲突。网络结果不确定时不要通过改内容来偷偷换键重复创建。
- 会话是单实例内存 `HttpSession`，30 分钟无操作过期；重启需重新登录，不宣称分布式会话或已完成 Redis 持久化。数据库业务数据保留。
- 第一方客户端额外发送 `X-Expected-User` 检查旧标签页账号是否变化；该值不能赋予权限。身份始终来自 Cookie 会话，所有资源 SQL 绑定该身份。
- 会话不存在/失效时仍返回 `UNAUTHENTICATED`，只有已登录为另一账号才返回 `SESSION_CHANGED`；页面分别提示重新登录或账号切换，不混淆原因。
- 登录/退出及写操作使用 CSRF。退出和换账号会取消旧请求、清理私有缓存并卸载旧表单。
- 未登录 401、归属不符或不存在 404、并发冲突 409、输入不合约 400；错误有服务器生成的 `request_id`，不返回密码、SQL 或堆栈。

健康接口仅返回基础状态，不暴露管理环境、组件详情或 Bean 列表。现在健康检查包含实际数据库连接状态，仍不表示队列、模型或未来模块已就绪。

HTTP 请求完成事件输出 JSON、服务器生成的 `request_id`、有限业务区域/方法、状态和耗时，不记录请求体、原始请求 URL、Cookie 或凭据。`offerflow.http.requests` 仅使用有限 area/method/outcome 标签；本机 JMX 的 `org.springframework.boot:type=Endpoint,name=Metrics,...` 提供指标入口，HTTP 仍只开放 health，未开启远程 JMX 监听。可用 JDK 的本地 JMX 客户端连接本工作区 API 进程读取；不存在公开 `/api/metrics` 接口。该基础不包含未来 Worker/Agent 追踪与运行页。

## 后台任务：已验证的离线边界

`JobService` 在一个事务内保存输入快照、任务、阶段、首条 Outbox 和幂等记录；执行结果与下一阶段事件同事务提交。Worker 从持久记录恢复 owner，以数据库时间、租约代次、输入版本和终态检查约束发布；处理器和传输等待都在事务外。`WorkerProcessProbe` 只是测试专用子进程入口，当前没有生产消息适配器、常驻派发/消费入口或隐式测试传输回退。

已提供受保护的 `GET /api/jobs/{id}`、`POST /api/jobs/{id}/cancel` 和 `POST /api/jobs/{id}/dispatches/{eventId}/retry`。重试体例如 `{"version":0}`，必须使用读取到的当前任务版本，沿用 Cookie、CSRF 和 `X-Expected-User`；仅允许仍有效的等待任务恢复当前已耗尽的派发。每次明确操作新增 8 次发布额度，保留原事件和累计次数，追加原子恢复审计；不重置阶段执行预算、不提前越过退避时间、不复活终态。请求成功只表示恢复排队，不表示已经发送或完成。当前没有通用创建任务的 HTTP 入口或任务运行页面。

任务日志用作用域 MDC 单一提供 `request_id/job_id/step_id/event_id`，不能再以 fluent key-value 重复写这些字段；嵌套调用、重复消息和异常路径均恢复调用者上下文。真实生产 JSON 编码器的回归检查会直接暴露编码失败，而非只看被 appender 吞下错误后的 JUnit 汇总。完整 broker、Agent 链路和运行页仍待后续验收。

## 先审查，再逐单元验证

代码与测试先按 `task.md` 完成审查和阻塞修复，再执行下列命令。修改代码或断言后先复查。没有部署可信 CI 审批门控，不把一行可修改 Markdown 当作独立审批。

前端单元（受控 API 替身，不连接真实后端）：

```bash
npm --prefix web run test:unit -- src/components/BackendHealth.test.tsx \
  src/api/client.test.ts src/features/BusinessFlows.test.tsx \
  src/features/calendar/time.test.ts src/features/calendar/CalendarFlows.test.tsx \
  src/features/learning/LearningFlows.test.tsx src/features/OverviewPage.test.tsx
node --test scripts/local.test.mjs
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

Surefire 负责 `*Test`，Failsafe 负责 `*IT`。集成测试启动实际 HTTP、独立 Cookie 与 MySQL，验证归属、CSRF、幂等/占用竞争、版本冲突与真实事务回滚；故障注入只替换指定失败写入，不把数据库替换成 Mock。升级实验核对旧内容、时间精度与迁移校验和，已包括 V5→V6 的四种派发状态及重复迁移。HTTP 集成上下文显式启用与生产配置相同的 JMX，避免 SpringBootTest 默认关闭它。升级库均为独立合成库，不打印密码、不清空日常库、不自动拉取 Testcontainers/Ryuk。任务专项的最小命令与分层结果见 task.md 第 20 节；测试传输不能替代真实 RabbitMQ。构建完成后再启动预览，不要让 Maven repackage 与读取同一 JAR 的启动过程并行。

报告分别在 `server/target/surefire-reports/`、`server/target/failsafe-reports/`；前端构建在 `web/dist/`。实际执行结果、审查摘要及浏览器证据统一登记在 `task.md`，这些命令本身不是通过证据。

### 本批可复验记录

`.cache/verification/calendar/` 保留历轮日志、真实 Chrome PNG、含提交与脚本哈希的结果 JSON，以及本地 `browser-check.mjs` / `lifecycle-check.mjs` 验收辅助脚本。它们是此工作区的实验产物，不是已接入 CI 的通用套件；新克隆不会自带被忽略的 `.cache/`。前者使用现有 Chrome、专用端口与随机合成账号，后者会停止/重启本工作区服务并核对数据哈希，不能在别人使用此预览时无提示运行。均不安装依赖或拉取镜像。

第一批历史验收为前端 39、后端 33 个单元；日历全量 54 个真实集成用例在 `d471793` 通过，随后认证提示修订在 `e37b5f0` 对其两个相关 HTTP 场景定向复验；不把复验重复算为新增用例。另有 4 个脚本单元、4 组真实启停实验和 14 组浏览器实验。真实窄视口为 390/320 CSS 像素，不等于实体手机兼容性认证；没有测量 30 分钟自然过期或实际 JDK 21 运行时。

交接后另修正共享提示文字的实际对比度：受影响的登录、表单与日历底色均重测，最低值从 2.8368077144297166:1 提升为 4.9697958475563535:1；源修订 `9b1b1da`、前后颜色/透明度、窄屏截图和限定范围见 task.md 第 15 节。这不是新增单元测试数量或全站无障碍认证。

第二批证据在 `.cache/verification/learning/`，包括逐轮失败/修复、最终 48/47 个单元和 67 个集成执行、V4 升级报告、11 组浏览器实验、18 张最终截图及真实请求/日志关联探针。浏览器服务错误场景为明确标记的 CDP 合成 503，不冒充真实数据库故障；另有实际 API 日志哨兵与本机 JMX 检查。两端构建通过，前端入口 535.65 kB（gzip 160.67 kB）的分包提示保留，未将其当成性能达标成绩。源码、断言与产物哈希见第 16 节及本地记录。

随后单独补强原始会话 Cookie 重放：独立无 Cookie store 的客户端验证登录轮换/注销后的读取拒绝，匹配有效 CSRF 的匿名续接写入仍为未认证，当前会话正向写入正常。没有用一次缺 CSRF 的 403 冒充会话失效证据。自审、真实失败修订和认证 3 个单元/1 个扩展 HTTP 场景结果见 task.md 第 17 节；没有据此宣称额外执行系统注册表。

## 离线评测基础

使用现有 Node，无安装、网络或模型调用：

```bash
node evals/cli.mjs validate
node --test --test-reporter=tap evals/foundation.test.mjs
```

本分支整合后实跑 14 个基础回归通过；校验的是 8 条历史合成文本样例、80 个全部 `not_run` 的设计以及 17 条设计链接。它们没有映射成已执行应用测试，不能与上面的日历验收数量互换，也没有 40 个已采集/测量的质量场景。

需要准备新实验时，按 `evals/README.md` 使用新的输出目录。输入只由允许字段构造，控制状态与 gold 分开；API 准备要求原始、未改动的加载结果，合法内容修改也必须保存到新的本地输入文件并重新加载。记录的来源哈希和输出对应同一快照，不把“来源文件”当成任意内存修改的证明。文件分目录/0600 不等于模型进程已被操作系统隔离，完整 T-23、T-25/T-26 及模型评测仍未完成。

## 发布边界

远端为 `https://github.com/Lily-yang3/OfferFlow.git`；当前连接账号没有推送权限，只在本地开发。未推送代码、部署或选定开源许可。本地账号、数据库迁移权限及内存会话不是生产安全方案；公网启用前仍须完成限流、部署、数据授权与保留政策等门控。
