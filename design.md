# OfferFlow 技术设计文档

版本：1.0  
更新日期：2026-12-06
状态：现有手动业务、任务/素材/提醒、模拟解析、版本化证据与模拟复盘，以及正式计划确认、原件工作台、复盘运行/SSE、介绍页和页面内存样例，均已有本机有界验证与协调者直接交接复核，来源和限制见 task.md 第 12–41 节。共享展示仍为 §30 的 `d590357`，后续源码未切换展示。DMX 环境凭据、合成配置的最小 API/Worker 启停和一次认证模型列表200各有证据；Spring AI 2.0.3 的受控 DMX 文本复盘另完成本机专项验证，已获协调者直接交接复核，见 §42。真实 ASR/OCR/模型、完整系统/质量评测与公网交付仍未完成。下文同时保留后续目标设计，不以架构图冒充已实现范围。

§43 后续保留独立本机候选：前端生产/测试源 `25d90c0`，API/Worker 复用 `1c50210` 已接受包；回环4218/8088与自有 MySQL/RabbitMQ/S3 不占用旧共享资源。协调者已直接复核并接受代表性模拟业务闭环及 §43.4 的已提交反馈修正，接受边界见 §43.5；外部供应商仍禁用。这是补充运行组合证据，不改写 §42 的原执行身份或扩大该批框架验证范围。

§44 记录 2026-12-06 的同候选进程恢复及短指南，均已获协调者直接交接复核：沿用原包、前端、配置与三个数据卷，无业务代码变更；新进程指纹与状态/停止入口另存，旧证据不覆盖。日志有关闭标记但触发原因未知，没有据此新增自动守护。`PlanService.get` 按当前时间重评，`PLAN_SLOT_EXPIRED` 与历史提交回执分开解释。[演示指南](docs/demo-guide.md) 链接现有实现，不替代本设计或扩大受管数据恢复、真实 AI、整平台及发布的已验收范围。

产品目标以 [prd.md](prd.md) 为准；执行顺序、人工决策和“先审查后逐单元测试”的流程以 [task.md](task.md) 为准。原审阅稿、架构图片和评测格式样例保留，不在此冒充新实现成果。

## DES-01：总体架构与边界

采用**模块化单体业务后端 + 独立 Worker**。同一个代码库按启动配置运行 API 和后台处理，不为每个模块创建微服务。

```text
Browser / React
  |
  +-- HTTPS / reverse proxy
        |
        +-- static web assets
        +-- Spring Boot API
              +-- auth / applications / calendar / learning
              +-- materials / evidence / plans / approvals
              +-- MySQL: reliable business and run state
              +-- Redis: sessions, cache, rate limits
              +-- private object storage
              +-- DB transaction: job + outbox
                    -> RabbitMQ -> Worker
                         +-- parse / ASR / image understanding
                         +-- agent runtime / model adapters
                         +-- results, usage, stage events
```

普通增删改查直接走业务服务；只有耗时作业进入任务通道。模型或 ASR 不可用时，普通业务继续可用。

模型只能申请调用允许的工具，不能直接获得数据库、文件系统或任意网络访问权。后台任务也必须从持久任务记录读取可信用户身份，重新检查资源状态与版本。

## DES-02：技术栈与工程约定

| 层次 | 选型方向 | 约束 |
|---|---|---|
| 前端 | React、TypeScript、Vite、React Router | 桌面优先，关键流程适配窄屏 |
| 请求状态 | TanStack Query | 服务端状态不再复制到多套全局状态容器 |
| 组件与表单 | Tailwind、shadcn/ui、React Hook Form、Zod | 复用组件，服务端仍执行校验 |
| 看板与日历 | 当前复用原生 React/CSS 交互，T-05 周视图与日程列表 | 不为外观下载未经批准的新组件；dnd-kit/FullCalendar 保留为后续候选 |
| 后端 | Java 25、Spring Boot、Spring Security | 开发、编译目标与运行均为 25；业务服务集中检查规则与归属 |
| 数据访问 | MyBatis-Plus 或验证兼容的数据访问组合、Flyway | 显式 owner 条件，迁移版本化 |
| AI | Spring AI 2.0.3 用于受控 DMX 文本复盘；ASR/视觉保留各自适配器 | 当前接入见 §6.9，不假定一个框架支持所有供应商能力 |
| 异步与调度 | RabbitMQ、Worker、Quartz JDBC JobStore | 调度器只触发检查，DB 保存业务事实 |
| 数据 | MySQL、Redis、S3 兼容对象存储 | 各自只承担明确职责 |
| 检索增强 | OpenSearch，后续按需启用 | 索引可重建，不替代原件和权限检查 |
| 可观测 | Micrometer Observation、OpenTelemetry、结构化日志 | 避免重复自动埋点和敏感内容记录 |
| 单元测试 | JUnit Jupiter、Mockito；Vitest、React Testing Library | 无真实网络、数据库和模型调用；JUnit 具体版本服从兼容的 Spring Boot BOM |
| 集成与页面验证 | 隔离基础设施，必要时 Testcontainers；Playwright | 所需依赖、镜像和浏览器须单独取得下载同意 |

前版只读核对过 Spring AI 2.0.x 与 Spring Boot 4.0.x/4.1.x 的兼容说明。后续经明确下载批准，Spring AI 2.0.3 BOM、`spring-ai-model`、`spring-ai-client-chat` 已与本项目 Boot 4.1.2 / Java 25 完成独立构建和定向验证，见 task.md §42；Spring、Reactor、Micrometer 仍服从现有 Boot 管理，不为引入框架升级平台。不使用 OpenAI starter 或另建传输；不能由本次结果推断所有供应商和框架功能均已验证。

Java 工程使用 Maven Wrapper，前端使用 npm 锁文件。M0 选用 Spring Boot `4.1.2`、Maven `3.10.1`，JUnit Jupiter 由 BOM 管理为 `6.0.3`，沿用 Jupiter 测试 API，不强行覆盖为早期方案中泛称的 JUnit 5。不使用 SNAPSHOT 依赖拼接系统，不通过临时安装大量依赖掩盖版本冲突。

Initializr 元数据曾返回带旧后缀的 `4.1.2.RELEASE`，其 Maven Central 父 POM 不存在；已核对正式坐标并修正为 `4.1.2`。Wrapper 的 Maven 分发包已对照 Central 的 SHA-512 校验，并将实际 SHA-256 固定在 Wrapper 配置中；Maven 项目设置将所有依赖来源镜像到已批准的 Central。精确前端版本以 `web/package.json` 和 `web/package-lock.json` 为准。

T-01 只安装 React/TypeScript/Vite、Spring Boot Web/Validation/Actuator 和相应测试基础。路由、状态库、表单、数据库、消息队列和 Agent 按后续任务逐步引入，不因为出现在上表就提前全部安装。M0 页面使用原生 CSS 和 `fetch` 验证健康检查，不为一个接口引入整套状态或组件框架。

项目来源为 `/Users/yuxuan/Projects/OfferFlow`，远端为 `Lily-yang3/OfferFlow`；当前仅在本会话的隔离工作区开发，不进入原主工作副本或移动硬盘、不推送。现有 Node 24.14.0、npm 11.9.0 和 Oracle JDK 25.0.4 可复用。2026-12-02 按用户决定将后端开发、编译目标与运行统一为 **Java 25**：POM 的 `java.version=25` 通过现有父 POM 绑定 `maven.compiler.release=25`，不启用预览特性，不升级框架或依赖。

本地启动使用 `JAVA_HOME/bin/java`，未设置时使用 PATH 中的 `java`；有界检查版本为 25 后才创建运行记录和启动依赖。验收同时核对 Maven 实际 release、应用 JAR 中全部自有 class 的 major 69、实际 JVM 与 API/代理就绪。仓库现无 Java 应用 Dockerfile、CI Java toolchain 或其他部署 JDK 配置，不为这次迁移新建环境管理体系。task.md 第 11–18 节保留当时 release 21 / major 65 的事实，真实 Java 21 验证不再是当前要求；新结果单独记录于第 19 节。

对象存储面向 S3 兼容接口，不把早期 MinIO 候选视为已安装或有维护保证。2026-12-02 经固定批次批准安装并验证 RustFS `1.0.7` 单节点、AWS SDK `2.59.15` / URLConnection，以及离线构建的 FFmpeg/Poppler 隔离镜像。实际条件提交、同字节访问与清理竞争见 6.3 和 task.md 第 25 节；这些本机合成实验不保证高可用、未来维护或生产稳定性。第 24 节保留未批准时的历史；清单外安装、拉取、克隆和数据下载仍受 G-02 约束。

## DES-03：领域模块与数据模型

### 3.1 模块职责

| 模块 | 核心职责 | 不允许做的事情 |
|---|---|---|
| auth | 会话、用户与角色、访问范围 | 信任客户端传来的其他用户身份 |
| applications | 岗位、投递阶段、轮次与资料版本 | 覆盖历史投递使用的简历 |
| calendar | 固定事件、空闲窗口、版本、冲突 | 在事务持锁期间调用模型或外部通知 |
| learning | 问题、修订答案、任务与完成事实 | 将模型建议直接当成已完成事实 |
| materials / evidence | 文件、解析版本、引用与删除状态 | 把上传内容作为系统指令 |
| jobs | Outbox、领取、租约、重试、取消 | 仅用进程内变量存状态 |
| agents | 工具循环、角色、上下文与预算 | 绕过业务服务直接写库 |
| approvals | 草稿、确认和幂等提交 | 接受模型自称“用户已确认” |
| usage / audit / deletion | 费用、受控审计与清理 | 把未知费用记为零，隐瞒清理失败 |

### 3.2 逻辑表

| 表组 | 关键字段与关系 |
|---|---|
| `users`、会话存储 | 登录信息、初始/旧时区、角色；密码强哈希，会话可失效 |
| `applications`、`interviews` | owner_id、岗位、阶段、轮次、version、关联资料版本 |
| `resume_versions`、`jd_snapshots` | owner_id、asset_id、内容版本、创建时间，追加而非覆盖 |
| `calendar_state`、`calendar_events` | 每用户 revision、显示时区与确认状态；事件开始/结束、类型、版本 |
| `assets`、`asset_runs` | V7 离线核心：owner/投递/面试组合归属、不可复用对象键、上传摘要/阶段/期限、版本、删除意图及核验/清理任务历史 |
| `material_parses`、`usage_budgets`、`usage_reservations` | T-12/V10：原件版本/摘要绑定、重试根/前驱、模拟解析任务；三层额度与按执行代次预留/结算 |
| `asset_versions` | 后续提取版本与来源链；本批未实现 |
| `evidence_items` | 资源与版本、模态、定位信息、提取器版本、派生内容引用 |
| `job_input_snapshots`、`processing_jobs`、`job_steps` | 持久输入、阶段、attempt、租约、领取代次、结果与检查点 |
| `agent_runs`、`tool_calls` | 角色、上下文引用、预算、状态、模型版本、工具结果引用 |
| `review_drafts` | 观察、推断、建议、缺失资料、引用及输入快照 |
| `plan_drafts`、`plan_items` | revision、基准日历版本、候选动作、来源与假设 |
| `approvals` | 用户、计划版本、动作摘要、到期时间、消费状态 |
| `learning_tasks`、问题记录 | 来源草稿项、修订答案、安排、状态和完成事件 |
| `reminders` | 事件版本、渠道、触发时间、状态 |
| `outbox_events`、`outbox_recoveries`、`idempotency_records` | 事件发送状态、累计次数与授权额度、追加恢复审计、幂等键与结果引用 |
| `usage_ledger`、`audit_events`、`deletion_jobs` | 用量预留与结算、操作元数据、清理状态 |

稳定使用统一主键形式，具体形式在核心契约任务中决定；不要暴露可猜测 ID 并把“难猜”作为唯一安全机制。

### 3.3 索引、约束与状态权威

常见列表索引以 `(owner_id, created_at, id)` 为基础；任务调度使用 `(state, next_attempt_at)`，提醒使用 `(state, due_at)`，证据按用户、面试和版本过滤。根据实际查询计划增加索引，不预先建立没有用途的大量索引。

唯一约束至少包括：

- `(owner_id, operation, idempotency_key)`：同一操作的请求去重。
- `(owner_id, approval_id, plan_item_id)`：正式学习任务不重复落地。
- 事件版本、渠道和提前量：防止生成重复提醒。
- 阶段任务的 owner、操作、输入快照和处理版本：识别等价处理任务。

输入版本、确认记录、费用和执行状态以 MySQL 为权威。Redis 丢失不应丢失业务结果；索引丢失应可从权威数据重建。

数据关联图：

```text
user
  -> application (JD snapshot + resume version)
      -> interviews
          -> assets -> versions -> evidence
          -> review draft
              -> plan draft + calendar revision
                  -> approval
                      -> learning tasks / calendar events / reminders

job / agent run / tool calls / usage
  -> reference the input snapshot and result revisions above
```

## DES-04：API、错误与前端事件

### 4.1 接口契约

T-01 已实现的基础契约为 `GET /api/health`，正常返回 HTTP 200、`{"status":"UP"}`；关闭管理发现页和内部详情。Spring Boot 4.1.2 默认启用 liveness/readiness 组，本阶段显式关闭，避免响应超出基础契约；部署时在 T-29 另行设计探针，不能照搬本地基础配置冒充生产就绪。后端默认仅绑定 `127.0.0.1`，前端使用 Vite 同源代理；健康状态不表示业务模块或外部依赖已实现。下表同时保留现有业务与后续目标契约，实际交付以当前 OpenAPI 与验收记录为准。

| 接口 | 语义 |
|---|---|
| `POST /api/auth/login`、`POST /api/auth/logout` | 建立与结束会话 |
| `GET/POST /api/applications`、`PATCH /api/applications/{id}` | 列表、创建、带版本修改 |
| `GET/POST /api/calendar/events`、`PATCH /api/calendar/events/{id}` | 经统一日历服务读写事件 |
| `GET/POST /api/assets`、`GET /api/assets/{id}` | 本人关联素材分页、幂等初始化和持久状态 |
| `PUT /api/assets/{id}/content?version=...`、`POST /api/assets/{id}/recover-upload` | 单次二进制代理上传、明确核对未知存储回执 |
| `POST /api/assets/{id}/complete`、`POST /api/assets/{id}/retry` | 幂等/CAS 提交核验与允许的有限恢复 |
| `POST /api/assets/{id}/delete`、`GET /api/assets/{id}/original` | 墓碑与异步清理、核对完整字节的本人原件代理 |
| `POST /api/analyses`、`GET /api/analyses/{id}` | 创建持久复盘运行（202）与读取权威快照 |
| `GET /api/analyses/{id}/events`、`GET /api/analyses/{id}/events/stream` | 有界历史事件与受保护的 fetch SSE |
| `POST /api/analyses/{id}/retry`、`POST /api/analyses/{id}/cancel` | 校验状态后的恢复或取消 |
| `GET /api/jobs/{id}`、`POST /api/jobs/{id}/cancel` | 已实现的任务元数据与 owner/CAS 取消，不包含输入/结果正文 |
| `POST /api/jobs/{id}/dispatches/{eventId}/retry` | 已实现的耗尽派发恢复；原事件增加有限额度，不重置执行预算 |
| `POST /api/plans`、`GET/PUT /api/plans/{id}` | 创建、读取与修订草稿，编辑推进 revision，不创建正式资源 |
| `POST /api/plans/{id}/confirmations` | 确认具体绑定版本并生成单次确认；此时不创建正式资源 |
| `POST /api/plans/{id}/submissions` | 显式消费有效确认，原子提交正式资源；处理中202，版本等冲突409 |
| `GET/POST /api/learning/tasks`、`PATCH /api/learning/tasks/{id}` | 列表、创建、修改与完成记录 |

上述表仍包含目标接口。当前实际路径与结构维护在 `api/openapi.yaml`，生成 `web/src/api/schema.d.ts`；日历实际路径见 4.5。素材、复盘运行/事件及版本化计划确认已实现，不存在通用 `/api/runs` 或单步 `/api/plans/{id}/confirm` 入口。计划仍将草稿、版本确认与正式提交分开，模型建议不能代替用户确认。素材写入复用 Cookie/CSRF/expected-owner/CAS，归属不符返回 404；二进制成功响应仍经运行时 schema 检查，错误沿用结构化 JSON。原件 `no-store`，不返回存储凭据、对象键或上传直链。

任务恢复请求体例如 `{"version":0}`，必须使用读取到的当前任务版本，返回新的任务快照；使用既有 Cookie/CSRF/expected-user 保护。归属或关联事件不存在返回 404，非法版本返回 400，CAS 或状态不允许返回 409。恢复操作成功不表示任务已发出或已完成；没有通用任务创建 HTTP 入口，内部 `JobService.submit` 留给后续获准业务接入。

写接口接受必要的资源版本和幂等键；分页、排序和筛选使用白名单，不允许客户端提交任意 SQL 条件。

### 4.2 错误结构

```json
{
  "code": "VERSION_CONFLICT",
  "message": "记录已被更新，请刷新后重新编辑。",
  "request_id": "11111111-1111-4111-8111-111111111111",
  "retryable": false,
  "details": {}
}
```

未登录 401；不属于用户的资源统一 404；状态/版本冲突 409；格式或业务参数错误 400/422；额度受限 429；依赖不可用 503。不要向前端返回堆栈、内部 SQL、供应商凭据或私有文件地址。

### 4.3 T-02–T-04 的本地实现边界

- 当前实际结构由 `api/openapi.yaml` 管理，snake_case JSON、规范 UUID、显式版本；前端生成类型并对响应做运行时校验。错误 `details` 当前为字段名到说明字符串的映射，后续域错误扩展须同步契约。
- `users`、`applications`、`application_stage_history`、`interviews`、`jd_snapshots`、`resume_versions`、`application_material_versions`、`idempotency_records` 由 Flyway V1 建立；这是本批次初始迁移，执行后不能通过改写 V1 来升级已有库。
- 业务使用 MyBatis-Plus 的 Boot 4 兼容启动器与显式 Mapper SQL；不借助默认 CRUD 忽略 owner。UUID 有专用 JDBC TypeHandler，时间统一按 UTC 存储。列表按不可变 `created_at,id` 分页，避免编辑后移动游标边界。
- JD/简历内容及绑定历史只追加；投递的 `material_revision` 与快照在同一事务提交。资料未提供时保存空文本并明确标识缺失，不生成虚假的分析结果。
- 创建先在同一事务声明 `(owner, operation, key)`；重复键用当前锁定读读取赢家，同内容返回原 id、不同内容返回 409。快照或阶段历史写入失败时，声明和业务数据一起回滚。
- 元数据、阶段和新增轮次使用投递版本 CAS；编辑轮次使用轮次版本 CAS，同时递增父投递版本。阶段的创建/实际变更与历史原子提交，重复当前阶段不制造事件。跟进日期只是日期标记，不直接写日历。
- Cookie 为 HttpOnly、SameSite=Lax，默认 Secure；只有本机 HTTP profile 关闭 Secure。标准 Security 表单认证负责会话固定攻击防护，写入校验 CSRF。登录协议是 URL 编码表单，不是 JSON。
- 当前采用单进程内存会话，30 分钟无活动过期、服务重启重新登录，不冒充已实现 Redis 分布式会话。只有 `local` profile 创建合成账号，不开放注册。
- 浏览器的 `X-Expected-User` 只检查陈旧标签页，不赋权；真正 owner 始终来自认证主体。换账号会中止旧请求、清理查询/Mutation 缓存并卸载旧表单，避免旧草稿进入新账号。
- 阶段写入成功后取消旧详情读取，以服务端响应同步详情版本，并使列表、详情和阶段历史一致失效；异步取消后再次检查账号身份。看板是独立的横向滚动及定位容器，防止隐藏标签越过其边界导致移动页面整体溢出。
- 数据库连接、socket 与 MyBatis 语句设置有界超时；重试不自动扩大为重复创建。公网限流、指标体系、密钥服务、备份恢复和外部处理仍需后续任务，不能把本地安全基线宣传为生产验收。
- 当前只在独立 MySQL 8.4 实例工作，日常库和 `offerflow_test` 分开；不使用已有的 MySQL 5.7，不自动拉取 Testcontainers 或辅助镜像。

### 4.4 异步事件

队列只携带 event_id、job_id、step_id、input_snapshot_id、attempt 和受控追踪信息，不携带整段转写、文件内容或用户访问令牌。

SSE 按运行保存有限的递增序号与阶段事件。重连先取当前快照，再补可用历史；历史已过保留期时明确刷新快照。用户离开页面不取消任务；所有事件查询仍检查 owner。

### 4.5 T-05 与可用性修订

- `GET /calendar` 按 `[from,to)` 读取同一事务快照（设置、含已取消的事件、有效准备窗口），范围最多 62 天、每类 500 条，超限明确失败而不静默截断。前端首批按周请求。
- `GET/PUT /calendar/settings` 保存显式确认的 IANA 显示时区，用日历 revision 防止覆盖。V2/V3 原样继承 `users.time_zone`，权威显示时区保存在 `calendar_state`；旧字段只作初始值，已有用户的确认标记为 false，新用户惰性建立状态行。登录和 `/auth/me` 都读取日历显示设置，不依赖登录时缓存的旧时区。
- 2026-12-02 的首用引导仅在已读取的 `time_zone_confirmed=false` 时显示说明卡和“先确认时区”主按钮；两个禁用新增按钮用 `aria-describedby` 指向原因。已确认仍显示紧凑设置栏，未取得设置时显示加载/错误而不是未确认提示。复用原 SettingsEditor、owner/revision 和缓存失效逻辑，打开后焦点移到表单标题，关闭返回入口；选择上海只改变草稿，确认才写入。1280/320 实际布局、键盘与错误恢复证据见 task.md 第 23 节，不用 DOM 属性测试代替排版验收。
- `POST /calendar/events`、`GET/PUT /calendar/events/{id}`、`POST /calendar/events/{id}/cancel` 管理正式事件；对应 `/calendar/availability` 路径管理准备窗口。创建返回原 id 的幂等重放，修改/取消检查资源 version，所有实际变化递增日历 revision。
- `?event=` 是一次明确的当前记录读取：该查询使用 `staleTime: 0`，仅在读取成功且 `fetchStatus=idle` 时创建编辑器并清除链接参数。缓存存在时 `isPending=false` 不代表新读取成功，`isFetching=false` 也可能是离线暂停；不能据此提前捕获旧 basis。打开后仍保留原编辑器 basis，不因后台缓存更新而静默重绑草稿。实际版本0→2的跨页反例、四项同字节回归与修正见 task.md §37。
- V2 新建 `calendar_state`、`calendar_events`、`availability_windows`，只增加 interviews 的归属关联唯一键，不改写 V1。外键约束 `(owner,application,interview)` 一致，生成列唯一键保证一轮一条有效预约。轮次视图通过 JOIN 读取预约，轮次表不保存另一份时间。
- 所有日历写入先建立/锁定 owner 的 `calendar_state`，持锁后以 current read 检查关联、版本、冲突、窗口与期限，再写记录与修订。锁查询只锁 state，禁止 JOIN FOR UPDATE 独占 users，避免与建 state 的外键 S 锁构成反向等待；V3 为此追加显示时区列，不改已应用迁移。CalendarService 是手动及后续学习/AI 写入的统一入口；取消轮次也经此入口，避免竞态留下孤立有效预约。无网络/模型/提醒发送处于事务持锁区。
- 写入接收带明确偏移的时间与 IANA 区域，Java ZoneRules 验证偏移，拒绝 DST 缺失时间，重复时间由用户选择具体偏移。UTC 持久化到 DATETIME(6)，纯日期仍为 DATE。前端用已有 Intl 的候选偏移回查，不让 Date 自动规范化错误时间。
- 准备窗口不占用忙碌事件，不约束面试/笔试/课程。只有 PREPARATION 类型要求窗口联合覆盖并检查可选 deadline；它是自主准备日程，不创建 T-06 学习任务。缩短/移除窗口若使已排准备失去覆盖，整个事务回滚。
- phase 0 的健康 UI 有完成时间、前台有界轮询、聚焦/网络/503 后失效重查。登录区保留原密码字符，并将输入错误、服务不可用、CSRF 失效和会话到期区分。`X-Expected-User` 遇到失效会话仍返回 `UNAUTHENTICATED`，只有不同的已登录用户才返回 `SESSION_CHANGED`；两者均拒绝请求。本批没有延长会话、弱化认证或前端内置密码。
- `scripts/local.mjs` 使用工作区摘要命名专用 Compose 项目、归属标签、记录的 PID 指纹及严格端口检查；只有现有镜像可启动，前端代理也必须真实就绪。状态先看容器 Running，再看 Health，不沿用已停止容器的历史健康值。启动不自动安装或构建，停止保留卷；`init-local.mjs` 仅在私有文件均缺失时生成独立配置。主副本和历史演示服务不在该入口的管理范围。

上述本批机制的实际验证、修复和剩余限制见 task.md 第 13 节。后续学习或 AI 正式落地必须复用同一日历事务入口，不另外绕过 owner 锁、版本或约束。

## DES-05：任务状态、幂等、确认与恢复

### 5.1 状态机

```text
CREATED -> QUEUED -> PROCESSING_ASSETS -> RUNNING_AGENT
  -> review_only: COMPLETED
  -> with_plan: WAITING_CONFIRMATION -> COMMITTING -> COMPLETED

branches:
WAITING_INPUT / RETRY_WAIT / FAILED
CANCEL_REQUESTED / CANCELLED / EXPIRED
```

必需输入失败时进入补充或重试；若用户同意仅用成功材料继续，建立新的输入快照，明确缩小分析范围。

### 5.2 Outbox 与 Worker

1. 同一事务写入任务和 Outbox。
2. 投递器向 broker 发送；不确定是否成功时可以重发。
3. Worker 通过持久状态、租约与领取代次领取阶段任务。
4. 保存结果前核验领取代次、输入版本、删除和取消状态，阻止失联后恢复的旧 Worker 覆盖新结果。
5. 结果和后续事件先提交数据库，再确认消费消息。

回收过期租约不等于无条件重做；先检查阶段是否已有有效结果。消息至少一次投递与业务幂等必须分别设计。

重试只有一个责任层，避免 SDK、HTTP 客户端、框架和任务各自叠加重试。超时、限流等临时错误有限退避；格式、越权、已删除输入不盲目重试。

供应商已执行但响应丢失可能产生额外费用；不能承诺全链路零重复成本。输出结构修复最多额外一次，仍不合格就失败。

#### 当前 T-09 持久核心与显式派发恢复

2026-12-02 离线核心验收点为 `b411ffd`，后续真实接入冻结点为 `6ce5941`，两批证据分别保留。V5 的输入快照、任务、阶段与 Outbox 由同一事务建立，等价输入/处理版本复用原任务；阶段结果及下一事件同事务保存。当前核心状态为 `QUEUED/RUNNING/RETRY_WAIT/COMPLETED/FAILED/CANCELLED/EXPIRED`；上方素材/Agent/等待确认状态机仍为后续目标。

执行锁序为输入快照 → 任务 → 阶段，恢复派发再锁 Outbox。消息全部字段必须匹配持久事件，owner 从持久任务读取；30 秒租约使用数据库时钟，Worker 每 10 秒续租，领取代次、worker、attempt、输入 revision 和终态共同保护结果提交。失联接管不清零执行预算，旧代次迟到结果不能覆盖；取消与完成在同一锁序下竞争。外部处理和等待发送确认均不占用这些业务事务。该机制约束本库有效结果与后续阶段发布，不保证外部执行或费用恰好一次。

首次发布额度为 8。既有缺口是 `outbox_events=FAILED` 后没有重排路径，等价提交也只返回原任务。新增 V6（不改 V1–V5）与受控恢复接口：

- 只接受本人、当前 job version、仍可用的输入及当前等待阶段的已耗尽事件；`QUEUED`/`RETRY_WAIT` 必须和阶段相符。已运行、完成、取消、失效、已耗尽执行预算或过时 attempt 不能重排。
- `publish_attempts` 始终累计，`publish_limit` 初值 8；每次明确动作只加 8，保留原 event ID/envelope、输入与处理版本。超过可表示的最高完整窗口 `2147483640` 时显式拒绝，不溢出或重置计数。
- 不绕过阶段的 `next_attempt_at`，不改执行 attempt/maxAttempts；发布退避按新窗口的 1–8 次计算，仍受有限额度约束。没有自动无限续加预算。
- 同一事务递增 job version 与派发 generation，追加 `outbox_recoveries` 审计并恢复 `PENDING`。审计记录旧累计次数/最后错误、旧 job version、恢复请求 ID 和时间；组合外键绑定 owner/job/event。它保留窗口历史，不伪造 V5 从未记录的逐次完整诊断。
- 旧 publisher 的迟到确认被代次拒绝；恢复与取消竞争后仍检查权威状态。已在途的重复消息可能抵达，依靠 Worker/DB 栅栏拒绝重复生效，不能把显式恢复当作消息撤回。

#### 真实 RabbitMQ 适配与独立进程

直接依赖官方 `amqp-client:5.30.0`，由既有 Boot BOM 管理；不新增 AMQP starter。实际 broker 为固定 arm64 平台摘要的 `4.4.1-management`，只绑定本机 AMQP，不开放管理端口。durable direct exchange、classic queue 与持久消息用于本机恢复；另有诊断 DLX/队列接收非法消息，没有自动 redrive。单实例 classic queue 不提供高可用。

`RabbitPublisher` 为每个事件创建独立 connection/channel，以增加连接开销换取明确的 confirm/return 关联。消息使用 `deliveryMode=2`、`mandatory=true`，`messageId=eventId`、`correlationId=requestId`，只包含任务元数据。5.30.0 客户端先同步调用 return listener 再处理后续 confirm；本轮实际验证未路由的 return+ack、满队列 NACK 和确认不确定重发。`CONFIRMED` 必须是本次发布已确认且没有退回，不代表已被消费。connect/handshake/channel RPC 各 3 秒、confirm 5 秒、shutdown 1 秒、heartbeat 10 秒；关闭 SDK 自动连接/拓扑恢复，重试计数仍由持久任务/Outbox 负责。

`RabbitConsumer` 手动确认，解码时核对 `contentType/contentEncoding/type`，将 `messageId/correlationId` 分别绑定 envelope 的 `eventId/requestId`，再由持久任务服务核对 envelope 字段与数据库记录；消息中的身份不能授予权限。持久投递属性由 Publisher 设置为 `deliveryMode=2`，不是 consumer 当前的解码检查项。有效结果和下一事件提交后才 ack，重复/已有领取/过时事件根据权威状态处理；未知持久化或 ack 结果不假装完成，而是停止 runtime，让重投与租约恢复继续收敛。非法消息 reject 到诊断队列，不无限 requeue。

`NOT_READY` 不能直接 ack 掉唯一消息，也不能无限 `basicNack(requeue=true)`。`deferDelivery` 按输入 → job → step → outbox 加锁，持久重排同 event、递增派发 generation 后才 ack；保留发布累计次数/额度、阶段执行预算和退避。迟到 publisher 确认因代次不匹配不能覆盖重排。额度已耗尽时保留 `FAILED` 并走既有 owner/CAS 恢复入口；只有 `PENDING` 带未来 `available_at`，`FAILED` 必须为 NULL。首轮集成发现并修复过终态 due 不符合既有 V5 约束的问题，未修改迁移或放宽断言。

`OfferFlowApplication` 仅在首参数为 `--worker` 时进入生产 `WorkerProcess`；其最小非 Web context 不启动 HTTP。`RabbitJobRuntime` 运行消费、每秒 Outbox 检查和租约回收；处理、pump 和 heartbeat 使用 daemon 线程，主线程等待 runtime 结果，防止失联后非可中断处理器让 JVM 悬挂。连接丢失/未知执行异常明确日志后非零退出，没有 OS 自动重启或静默测试 fallback。修复依赖后显式重启，先从 DB 权威状态继续，不信任上次内存进度。

步骤必须显式注册为 Worker context 的 `JobWorker.Handler` Bean，Bean 名是步骤名。T-10 在显式启用素材配置时注册 `asset.verify` / `asset.cleanup`，生产 JAR 含实际存储与 Inspector 实现，没有 AI Handler。空 registry 明确 WARN，未知步骤持久失败 `UNSUPPORTED_STEP`；两个 `*ProcessProbe` 仅在测试源码，不进入生产 JAR。`scripts/jobs.mjs` 提供归属保护、固定镜像检查、私有初始化及前台 Worker 启动；不替代进程监督或部署。Web/DB 健康、存储可达与实际 Worker 就绪分开。

### 5.3 确认事务

确认绑定当前用户、计划 revision、输入快照、日历 revision、动作摘要和有效期。客户端或模型提供的布尔值不是权限来源。

事务内先核验会话、CSRF、归属和幂等记录：

- 完成的同内容请求返回原结果，不因原请求中的日历版本现已过期而拒绝成功结果重放。
- 同键不同内容返回冲突。
- 相同请求正在提交时可返回 202 和同一个结果查询地址。

对新提交锁定当前用户的 `calendar_state` 行；所有手动或 AI 日历修改都走这一服务。检查权限、资源版本、固定事件、空闲窗口、时长和期限，写入任务、事件与待发送提醒，消费确认并递增日历版本。

事务中不调用模型、邮件或其他外部网络。等待用户确认时落库并释放 Worker，不保持长事务。

“先查询没有冲突，再直接插入”不能防止并发冲突，必须通过统一写路径与事务控制验证。

计划读取会按当前来源和日历重新评估；提交自身也会推进日历版本并创建事件，因此这些评估不是原提交回执。`SUBMITTED` 的详情、列表和逐项信息仅展示历史计划与当前变化，不套用草稿重审提示；原回执仍须成功读取且为 `COMPLETED`、资源匹配后才展示创建结果。缺失、处理中、失败、不可读与原意图恢复保持各自语义，`DRAFT` 的确认条件不变；本次展示修正没有改变任何事务、权限或幂等逻辑，见 task.md §43.4。

### 5.4 取消、改期与删除

取消停止后续步骤，不能保证供应商立即停止计费；取消后的迟到响应不能发布成功结果。

改期增加事件版本，旧版未发送提醒失效；发送前再次核验。已送达的消息不能撤回，外部超时造成的发送不确定性单独记录。

删除先写墓碑，拒绝新的 API/工具读取和在途结果提交，再清理对象、派生数据、缓存和索引。签名链接的撤销限制见 DES-12，不把数据库墓碑等同于撤回所有已分发内容。

## DES-06：多模态处理与证据

### 6.1 感知流程

| 输入 | 处理 | 需要保留 |
|---|---|---|
| 音频 | 校验、切片、ASR、重叠去重、偏移合并 | 原始文件、真实时间范围、转写版本 |
| 图片 | 受限解码、OCR、按任务视觉分析 | 原图、提取器版本、可确认的位置 |
| PDF | 文本/页面解析，必要时处理扫描页和图表 | 页码、片段、文件版本 |
| 文字 | 校验、分段、结构化 | 来源与稳定片段 ID |

模型输出依旧可能有错。用户修正转写后建立新版本，不覆盖来源链。说话人不确定时保留未知，不从声音猜测身份。

### 6.2 引用契约

证据至少包含：

```text
evidence_id / owner_id / interview_id
asset_id / source_version / modality
locator / extracted_content_ref / extractor_version
```

音频定位到实际毫秒区间；文档定位到页或片段；图像只在有依据时标注区域，否则只定位原图。引用存在、权限有效、版本有效是程序可检查项；引用是否支撑结论需要独立质量评估。

首版按当前面试资料范围读取；后续再上混合检索。检索在排序前过滤用户、状态、版本和范围，不能从全量结果中最后才删掉别人的资料。

### 6.3 T-10 私有原件、受限核验与可恢复清理

离线核心 `8e32b55` 的交接复核已通过；真实闭环最终代码为 `298ff6f`。当前包含受保护二进制 API、SDK 私有对象接入、生产核验/清理 Handler、弃传扫描、素材 UI 与对应 OpenAPI/类型，不靠测试 Handler 或浏览器 MIME 伪造成功。原件核验不等于转写、证据抽取、OCR 或模型总结。

`assets` 保存单次上传的不可变目标、声明类型/长度、服务端摘要、上传 token/阶段/一小时期限、版本和删除意图；`asset_runs` 追加核验/清理意图及任务。owner、投递与面试通过组合外键保持一致。声明仅用于预检；`AssetTransfers` 暂存完整字节并计算 SHA-256 后提供 `stageUpload/recordStored` 的事实，随后还须真实核验，回执本身不能进入 `READY`。

完成上传时，在资产锁内重查 owner/CAS/阶段/期限，将输入、任务、首条 Outbox、run 关联、当前任务指针与幂等记录放在同一事务。锁序为幂等记录→资产→既有 input/job/step/outbox；外部传输和解码不在持锁事务内进行。Worker 的 `sourceForLease` 先续租并校验代次，再从持久 job/run/input 恢复 owner、原件和用途，不信任消息内的 owner 或传入 Lease 的正文。它只非锁定读取资产；结果提交不反向锁资产。

展示状态从已提交检查点投影，必须匹配持久 run、用途、asset ID、摘要及媒体规则。删除先持久化墓碑、使核验输入失效、建立独立 cleanup 意图；迟到回执不能清除墓碑，迟到核验不能重新开放读取。清理成功还要求正确策略、明确零字节和屏障标记；失效清理输入显示 `DELETE_FAILED/INPUT_UNAVAILABLE`。生产 `AssetMaintenance` 每 60 秒最多扫描 25 项，原子 `expire` 后复用同一清理链，异常有明确日志。

每次执行意图最多三次自动尝试。耗尽派发复用 T-09 的显式恢复：同一 event ID 追加有限发布窗口和审计，不重置累计次数或执行预算。执行失败后的用户显式重试建立可追溯的新 run/input/job，保留旧任务，处理版本仍为 `original-v1`；内容核验不合格不能通过反复重试同一字节变成成功。

**实际存储协议：** 浏览器没有 S3 凭据或预签名 PUT。后端对不可复用键用 `If-None-Match: *` 条件创建；SDK 单次请求最多一次尝试，不自动重发结果不确定的 PUT。`can_recover_upload` 由服务端决定，只允许已暂存且仍有效的未知回执核对，不把整个 `UPLOADING` 状态都当作可恢复。新请求在墓碑/期限/版本检查后才获准传输。

启动检查专用桶从未开启版本、无 lifecycle、无 bucket policy，不能默默接纳旧版本或屏障过期规则；运行期间操作者须保持这些不变量。删除用同键永久零字节对象替换活动原件，metadata 只留 `offerflow-deleted=permanent-empty-v1`，再 HEAD 核实长度与标记。不直接删除键，防止迟到条件写补回。真实 RustFS 实验在 2,000,000 字节请求已通过 SDK HTTP transport 发送 1,000,000 字节后暂停，先完成屏障，再释放剩余 body，迟到写得到 412；不是只在 SDK 签名前暂停，也不假称控制了存储内部的精确提交点。

`OriginalStore.verified` 同时核对长度、存储摘要和完整读取后的 SHA-256；原件响应前再次核对当前访问资格，不能仅 HEAD 后透传。代理返回 `no-store`；已开始的读取或已下载文件不可撤回。空屏障不代表介质安全擦除、备份撤回或整个 T-14 完成。

`AssetSpool` 为 web/worker 各设独占文件锁与两槽、私有目录/文件权限、长度加一的上限读取和两分钟单调时钟复制期限；拒绝链接路径，启动清理该角色孤儿临时文件，关闭时清理。Tomcat 连接空闲限为 15 秒；实际停发 body 的 HTTP 实验约 15,070 ms 失败并释放槽，后续上传可用。SDK connect/socket/API 限时分别为 5/60/120 秒；传输客户端 180 秒超时不等于后端已经撤销，未知结果仍须查询。

`MediaInspector` 使用固定镜像内的 ffprobe/ffmpeg/pdfinfo/pdftoppm，检查 magic、真实格式和完整解码；PDF 全页渲染成功还须没有诊断输出。容器无网络、只读、非 root、无 DB/S3 凭据，仅挂载单个只读输入；1 CPU、512 MiB RAM、64 PID、cap-drop ALL、no-new-privileges，工作/tmp tmpfs 分别 64/16 MiB。探测/解码限时 15/65 秒，宿主等待再加 15 秒；工具输出仅在内存有界保留 64 KiB，清理异常明确记录。限制格式不是全面恶意软件防护。

真实 API、六种格式、完整字节变更拒绝、存储故障耗尽/显式恢复、弃传、强杀 Worker/代次接管与 Chrome 证据见 task.md 第 25 节。租约/退避/一小时期限由受限 fixture 加速的部分明确记录，不称自然等待。素材 UI 按两秒查询活动状态，显式刷新重读同一 owner 范围；不扩展通用运行页或 SSE。

### 6.4 T-12 明确模拟的解析与用量（本机专项完成）

`ProviderAdapter` 隔离报价与单次调用，T-12 当时只有 `DemoProvider/demo-v1`，无真实 endpoint、SDK 重试或供应商回退。它仅使用已核验的格式/时长/页数生成固定模拟结果，不读取原件正文。普通配置默认关闭；`local` profile 默认开启，可用 `OFFERFLOW_PARSING_DEMO_ENABLED=false` 关闭。`GET /api/parsing/capabilities` 明确能力，客户端仍需逐次意图确认，所有模拟结果携带 `simulated=true`；API 与 Worker 必须使用一致配置。后续默认禁用的原件协议实现另见 6.7，不改变本节历史执行身份。

新增 V10，不修改九个已应用迁移。`material_parses` 保存不可变 source version/hash、媒体事实、处理版本、报价、场景、job、root 与 previous；组合外键保持 owner/原件/job 一致，同前驱只有一个 successor。根行的数据库 `root_id` 为 NULL，读取映射为自身 ID，后继仍用非空组合外键指向根，避免 MySQL RESTRICT 自引用让根行永远无法清除；不采用关闭外键或级联删除。创建/重试采用 owner+操作幂等键并锁资产，拒绝墓碑、未核验来源、旧版本及同原件活动任务。解析列表按创建时间/ID 游标分页。素材删除沿现有资产锁，使所有活动解析输入失效，再创建原件清理任务。

Handler 的准备事务按 **资产 → input/job/step → 全局/账号/根预算 → 预留行** 锁序执行：先验证当前 lease，再插入引用 step 的预留，避免外键共享锁先于 input 锁形成反向竞争；提交后才调用 Provider。不信任传入 Lease 正文，来源恢复自持久 job/run/input，并重查原件版本、摘要和媒体事实。结算只锁三层预算/预留，不反向取得资产或任务锁。

正文先作为提案返回，只有 `JobService.complete` 接纳当前 lease/generation/input 后才保存到原有 `job_steps.result_json`。读取还要求未删原件、有效完成状态、run/source/处理版本/代次绑定以及匹配的已结算预留；禁止 Handler 先写可见正文。取消、失效、旧租约不会产生新正文；实际调用用量独立结算，不因任务失效假装未发生。删除后新读返回 404；历史物理清除未提前纳入本批。

`TranscriptAssembler` 采用 10 分钟窗口/10 秒重叠，60 分钟最多七片，乱序按片号合并；缺片、重复片号、越界/非法文本失败。仅不同片内文本和全局起止时间完全相同才去重，不能删掉真实重复措辞；无法识别必须显式标记且正文为空。PDF 每页必须有片段或显式未知，图片不虚构页码/区域。每份结果最多 100 片、每片 120 字符及整体 20,000 字符；`s1...` 是结果内部序号，不是 T-13 的证据 ID。

模拟报价使用 `DEMO_CREDIT/demo-units-v1`，整数微额度，按音频向上取整分钟、图片一份、PDF 页数预留，每单位 1,000,000 微额度；不代表真实价格。root 共享 600 额度/六调用，账号 UTC 日 1,000/200，全局 UTC 日 10,000/2,000。三层预算同事务原子准入，失败全部回滚，唯一 `(owner,step,generation)` 防重复计账。限流明确未执行时结算零；格式错误但用量已知仍结算；未知/超报用量保持预留并拒绝成功。进程丢失留下的 `RESERVED` 在 lease 失效或代次改变后对外显示未知，不能无依据释放或按零记账；迟到已知回执可幂等结算，但不能恢复旧正文。

`489ec68` 已完成冻结后自审、定向单元、真实 MySQL/HTTP/升级与生产 Worker/S3/RabbitMQ 验证；真实 Chrome 的最终 22 项断言、11 张截图覆盖持久结果、未知用量耗尽、取消恢复、删除、账号隔离及两种错误响应。本机已发布相同应用类和前端字节，并完成协调者直接交接复核（task.md §27.8），不称独立审计。V10 现已应用日常库，后续修订必须追加迁移，不再改写 V10。

本节 T-12 当时未包含真实供应商费用对账、真实转写/OCR/模型质量、通用运行页、来源引用修订或完整 T-14；后续证据修订和当前派生清理分别见 6.5/9.3。T-12 原始审查、分层测试、失败修正、时间注入与发布边界仍见 task.md 第 27 节。

### 6.5 T-13 版本化证据与当前面试检索（本机已发布并完成直接交接复核）

每份原件最多一个证据文档；从有效完成的解析通过明确的 POST 意图建立或切换当前来源，不以 GET 偷偷物化或以未完成结果替换当前来源。文档整体版本单调递增；来源切换和人工纠错都追加不可变版本，旧版本仍可按确切 ID 查询并标注过期。同一个解析片段的 `evidence_id` 为持久 UUID，人工修订不改变它；再次选择历史来源也创建新文档版本，不能让旧引用重新有效。引用身份是证据 ID 与版本 ID 的组合，不单凭片段数组下标。

V11 使用文档、版本、片段身份和版本正文四表；组合外键绑定 owner/document/asset/parse，正文不能拼入其他来源片段。版本记录原件版本/SHA、处理版本、原解析检查点摘要、内容摘要、变更类型、说明及创建时间。人工修订只改变当前片段文字/无法确认标志，不允许客户端修改来源、模拟属性或定位坐标；未知片段必须为空，确认文字不得为空，每段最多 2,000 字符、整体最多 20,000 字符。

写入按幂等记录 → 资产 → 对应核验、解析 input/job/step → 文档顺序加锁；资产锁与删除/解析入口共用，事务中重新检查墓碑、原件版本、有效完成检查点/结算和文档 CAS，不在事务中调用媒体或外部服务。同键重放指向原版本，不覆盖后来的修订。资产删除后全部新读取拒绝，物理派生清理在 T-14 接续。

T-13 当时仅接纳 `demo-v1`，数据库、API 和页面保留模拟标志；人工编辑不是原文校验。后续 V17 另允许 `openai-file-v1`，回环来源仍保留模拟标志，修订不会变成真实识别。没有可靠时间/区域时定位不可用，不把模拟坐标作为播放器跳转或证据命中位置。当前面试检索为有界字面包含匹配，复用转义 `%`/`_`/`!` 的 `ListQuery.search`；SQL 在排序和分页前过滤可信 owner、面试范围、原件墓碑、当前文档版本与有效解析输入。历史正文仅经明确的版本查询返回，当前检索不混入旧版或无法确认的空白片段；不声称语义检索或引用支撑质量已验证。

页面取同一素材已知的最高版本且保持单调，不能让不同请求的合法旧快照覆盖已知新版状态；写入仍由服务端 CAS 决定。带片段的深链接必须在所选版本的片段集合中命中，否则拒绝展示正文。草稿不因查询串变化或失败刷新而丢失，也不自动重基；换 owner 或页面路径则卸载。业务页面采用登录守卫内的模块级 `lazyPage`，加载失败仅由用户显式重新加载恢复。实际字节图谱、跨快照红绿回归、真实锁竞争/升级和发布边界见 task.md §28；最终复核及前端单元/核心分页/浏览器各自范围见 §28.8。这些不是全站无障碍或模型质量认证。

### 6.6 T-19 原件与证据工作台（本机组合已验证，尚未发布）

`AssetPreview` 经受保护的原件接口显式读取完整字节，核对已保存的长度和 SHA-256 后才创建本页 Blob URL；不直接嵌入存储签名地址，也不以响应状态代替完整性。真实 `<audio>`、`<img>` 和浏览器原生 PDF 各自使用原件，证据修订仍使用原不可变来源/版本规则。模拟片段只可选中对照，不据其时间/页码自动 seek 或跳页。

原件请求和本页媒体回收接入既有账号/上下文与私有数据代次屏障；迟到结果不得在离页、身份变化或相关删除后重新物化。关闭时释放 Blob URL，音频停止并清除 source。桌面并列、窄屏分区，显式载入/关闭均可用键盘。该屏障只负责当前页面，不撤回已打开的其他 PDF 标签页或已保存文件。

`9058957` 的受影响组件与真实组合、`235e498` 的通知文案红绿及最终 51 项真实组合断言分别绑定各自来源，见 task.md §34。浏览器未替换 WebCrypto 或媒体解码；等长一 bit 损坏在实际 SHA 校验处拒绝。原生 PDF 的文档就绪不等于页面已绘制，最终助手另以真实目标截图的两个色块区域确认两页已渲染；旧过早截图原样保留。这些证据不是其他浏览器、全站无障碍或真实识别质量认证。

### 6.7 T-15 默认禁用的原件协议与费用估算

使用既有 Java HTTP/Jackson 实现 `OpenAiFileProvider`、`OpenAiClient`、`OriginalInputs`，无新增依赖或 Spring AI。`DISABLED` 为默认；`LOOPBACK` 只接受显式非特权端口的 `http://127.0.0.1:端口/v1`，`EXTERNAL` 只接受官方 HTTPS `/v1` 且要求批准引用/地域声明。禁止凭据 URL、query/fragment、代理与重定向；适配器不另做自动重试或供应商回退，地域字符串不是供应商保证。独立 Worker/恢复 CLI 显式导入协议配置与相关组件，禁用时仍可正常启动既有业务。

非秘密 `Policy` 冻结模式、端点、模型、费率、token/预算上限及批准/地域声明；摘要形成 `openai-...` 策略身份，不包含密钥。新建和需要再次确认的续接携带 `ProviderConsent(mode, policy_id)`，服务端在创建任务/用量之前比较；重试/Worker 同时核对原运行 quote。页面每次策略变化清除旧确认，A→B→A 也不能复活旧勾选。旧幂等意图先按原请求查重，不能把重放升级为新的配置；旧 DEMO 请求形状与历史账本保留。

原件只能经服务端授权的 `OriginalInputs` 读取，核对已保存的版本、格式、完整长度和 SHA，并在有界暂存/调用后清理。音频 multipart `/audio/transcriptions` 限 25,000,000 字节/60 分钟，当前采用 duration 计价契约；图片用内联 `input_image`，PDF 用 `input_file`、`filename` 与 `data:application/pdf;base64,...`，分别限 10,000,000 字节，PDF 另限 20 页。不调用 Files API，不发文件 URL。每请求最多 30,000,000 字节，响应最多 262,144 字节，单次逻辑调用最多 25 秒；生成 token 有配置硬上限。

协议正文没有可信时间、页码、图片区域或说话人定位。`TranscriptAssembler.unlocated` 保留整体 8000 UTF-16 上限，按不拆代理对的最多 1000 长度片段无损切分；最坏允许九段，覆盖边界处避开代理对造成的额外片段。不能套用模拟 PDF 页码或窗口时间。来源处理版本及模拟标志贯穿解析、证据、报告和草稿，不因人工编辑洗成真实。

费用使用 USD 整数微美元及冻结价格；预留按最大输入/输出和普通输入价取保守上界，结算估算按真实回执的普通/缓存输入与输出分别计算。缓存 token 必须有效；缓存细节缺失、非零缓存但对应费率缺失、用量回执未知都保留 UNKNOWN，不把上界称作精确账单。免费 `/responses/input_tokens` 不构成收费生成：失败且生成未发送时已知零、释放费用预留，但保留尝试计数。生成发送之后的超时/丢失回执不能全局归零。

既有资产、input/job/step 与三层预算锁序不变；外部 I/O 不在持锁事务内。原件版本/墓碑、租约代次及取消在发送和发布边界重查；已发生的费用独立于能否发布正文。不同价格策略共享相应账号/全局日预算，DEMO/协议共用同一活动执行约束，不能靠换模式重新获得无限次数。V17 追加协议报价、问题类型、证据来源及私有动作状态约束，不改写 V1–V16；V16→V17 的旧数据/checksum/重复迁移实验证据单列。

本片只用合成原件及回环桩验证协议与控制链，具体原始失败、有效 JSON 的响应体上限 mutation、真实 DB/S3/Worker/HTTP/浏览器与来源映射见 task.md §39。它不是供应商兼容性、真实识别/模型质量或账单对账通过，外部启用仍受原门禁约束。

### 6.8 DMXAPI 默认关闭适配与本机验证

新候选为 `dmxapi-review-v1` / `dmxapi-audio-v1`，使用独立 `ProviderChoice.DMXAPI`、分通道能力与 `dmxapi-...` 同意身份，不改变旧 OpenAI 字段、USD 报价或 DEMO 请求序列化。未知版本显式拒绝，不落入模拟分支。当前只准入明确的本机 LOOPBACK 合成配置；精确外部目的地限定国内站 HTTPS `/v1`，但 EXTERNAL 始终未就绪，没有运行开关能把未核计费契约标为可信。

`ProviderHttp` 只共享原有有界传输、无代理/重定向及 fence；OpenAI 明确保留自己的免费 count 语义，DMX 每次请求都按可能收费发送处理。DMX Chat 不使用 `/responses/input_tokens`、Responses 或原生 tools；业务 `TOOLS` 经过现有白名单/owner/参数验证，完成动作作为不可信文字数据继续。私有 `dmxapi-chat-decision-v1` 数组只存模型、完成编号和原始 Decision，严格校验字段及语义一致性，不与 Responses 检查点互换，也不向公开 DTO 暴露。原件不进入文字复盘适配器的依赖。

音频复用原件 owner/version/hash/字节核验，以 multipart 发送所选原件并只采用有界 text；无真实用量契约时不从播放时长或其他模型 usage 推算费用。仅 LOOPBACK 使用显式合成 CNY 价格及上界，音频保留全部 UNKNOWN；文字缺缓存信息/适用费率或无法解释的总用量同样保守保留。稳定 `dmxapi-loopback` 命名空间不含 Key/价格标签，和旧 USD 分账但共用执行槽。V18 追加精确 CHECK，旧迁移不改。

恢复门禁覆盖所有明确支持的 USD/CNY 协议和每次 Worker start/prepare/send，而非只看 `!simulated()`。既有费用结算与已完成 key/body 回读不被清零或升级；已有报告的计划审核看配置和来源有效性，不把新调用 `enabled` 当成普通操作权限。缺失费用不冒充已补齐，没有对账解锁入口。

后端凭据来源由 `OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE` 明确选择 `ENV` / `KEYCHAIN`，默认保留 `KEYCHAIN`，失败不回退。`ENV` 使用私有 `.env.app` 的 `OFFERFLOW_DMXAPI_API_KEY`，由既有 API/Worker 配置入口传递；Key 不作为配置 record 字段，不进入 DTO、策略身份、运行清单或日志，只有真实调用已准入后才由惰性 supplier 取值。缺失/非法值只返回安全原因，且不 trim 或剥引号。无回显本机输入命令只填专用键、保留其他配置并原子替换为 `0600` 文件；已有非空 Key 或并发变更不覆盖。前端子进程不继承 DMX 变量，不导入 `.env.app`。

macOS 路径仍是固定 service/account 的非 shell 查询，保留独立读取许可、5 秒和字节上限；停止自有子进程但不把未确认退出称作成功。当前 EXTERNAL 硬门禁使两种真实读取都不可达；启动/能力查询/DISABLED/LOOPBACK 不调用真实凭据读取器。凭据路径修订不改变 V18、费用预留或恢复停发规则；独立开发元数据诊断不等于生产 API/Worker、真实生成或账单接通。

有界验证与来源选择见 task.md §41 和 `evals/records/dmxapi-validation-v1.json`，不是独立评审或真实 DMX 服务验证。协议 IT 使用进程内生产 Handler；另外的 `dmx-runtime-v5` 才是打包 API、独立 Worker、真实 Chrome 和受管备份/恢复链。恢复顺序为隔离导入 → 删除 journal 重放/净化 → READY → 正常 API/Worker。两币种备份后费用确实回滚，持续503门禁阻止将旧余额重新消费；保留的私有正文和10份 DMX 检查点与原协议响应配对，删除运行的正文净化。诊断 SQL 显式 utf8mb4 并将每列 UTF-8 字节与数据库 binary SHA 比较；原恢复 dump/import 已有同一字符集，未因诊断缺口改写生产恢复逻辑。实际页面对 CNY/恢复提示、窄屏与原生键盘确认/提交单独取证，不用组件断言代替排版。

### 6.9 Spring AI 2.0.3 受控文本桥接

当前 DMX 文本路径为 `DmxApiReview → ChatClient → DmxApiChatModel → DmxApiClient → ProviderHttp`。每次调用创建独立桥接并捕获原 `ProviderCall`，只接收一个 SystemMessage 和一个 UserMessage；拒绝媒体、模型/采样/token 覆盖和额外工具配置。原模型名、`max_tokens`、`stream=false`、请求/响应上限、发送围栏、凭据读取及计费检查仍由原客户端处理，不新建 HTTP 客户端或运行循环。

该 ChatClient 显式使用 NOOP 观察器与 `NoOpTemplateRenderer`，资料中的花括号、JSON 和换行按原文传递；工具执行资格恒为 false，关闭框架内部会话历史，不注册工具回调。业务 `TOOLS` 仍返回既有 AgentRuntime / AgentTools，经过原白名单、归属、参数和检查点验证；模型原生 `tool_calls` 不会触发框架自动执行。429/503 不由新增框架重试，预发送围栏失败不会外发，也不会污染后续独立调用。

私有响应元数据保存原客户端的可空费用结果，不把框架默认 token usage 当成可信收费回执或零费用。`dmxapi-chat-decision-v1` 的持久结构不变，无新迁移；旧检查点续接、已完成动作跳过、CNY 账本、候选计划与正式提交边界保持。

能力字段 `spring_ai_integrated=true` 仅表示这个框架切片确实进入生产调用路径，`real_provider` 与 `dmxapi.enabled` 仍各自判断。OpenAPI 与前端接受 boolean，以兼容旧展示的 false 和新源码的 true，不以框架标志开启供应商。OpenAI Responses、音频、原件解析和多角色目标没有在本批迁移。

来源 `1c50210` 的23项后端定向单元、72项前端用例、独立包和1项真实隔离 HTTP/MySQL/S3/回环 DMX 闭环分别保留证据（task.md §42）。该闭环使用进程内生产 Handler，不是独立 Worker、浏览器、AUTH 或真实模型验证；新包未替换共享展示，EXTERNAL 硬禁保持。

后续 §43 用同一个包实际启动 API 和独立 Worker，并由新前端解析 `spring_ai_integrated=true`、供应商禁用的能力组合。独立 Worker 完成合成原件核验、DEMO 解析和 `demo-agent-v1` 复盘；浏览器分别建立草稿、取得服务端确认并正式提交，随后读取同一任务/日程。该流程不调用 DMX 桥接或真实供应商，不能当成额外的框架模型质量验证。前端两处说明与本地图标修正不改变已验证的后端包；图标修正前后33个业务 JS/CSS 文件逐字相同。

## DES-07：Agent 与受控工具

### 7.1 单 Agent 基线与多角色目标

先实现共用运行机制和单 Agent。增强阶段加入：

| 角色 | 输入与输出 | 限制 |
|---|---|---|
| 主控 | 目标、约束、素材状态 -> 路径和整合草稿 | 按需委派，不要求所有任务都经过三个角色 |
| 复盘 | 转写、图片、简历、JD -> 观察、推断、建议与证据 | 只读授权资料，有界补查 |
| 准备 | 复盘、岗位、可用时间 -> 学习任务和候选安排 | 可试排，无正式提交权限 |

固定的“复盘后准备”可由工作流调度。只有开放目标需要动态选择时才调用主控模型，不为了结构图额外消耗模型。

### 7.2 运行循环

```text
load state -> model selects next action
  -> validate tool, args, identity, version and budget
  -> execute allowed tool
  -> checkpoint result reference and usage
  -> continue / ask for input / wait for approval / finish / fail
```

框架工具调用是后续可复用方向，不能绕过应用级状态、拦截和预算。当前 §6.9 只接入框架消息/模型抽象，工具仍由既有 AgentRuntime 执行，不启用框架自动循环。多角色目标中，专家有独立上下文、工具范围与停止条件；使用结构化结果和证据引用交接，不复制全部历史。

初始建议总上限：8 次模型请求、20 次工具调用、180 秒 Agent 活动执行。子 Agent、重试与修复共享这一个总额度；排队、解析与人工等待单独计时。实际金额在 G-04 确认，不能把未知价格当免费。

### 7.3 工具

`get_case_context`、`search_evidence`、`get_evidence_detail`、`inspect_image`、`get_calendar`、`propose_slots`、`get_learning_history`；增强阶段增加受控的 `delegate_review`、`delegate_preparation`。

工具 schema 描述输入输出，但 user_id、访问范围和凭据来自服务端上下文，不由模型填写。正式确认与提交不是分析 Agent 的普通工具。

费用在调用前预留，调用后结算；超时导致用量未知时保持待核对。预算服务不可用时拒绝新的收费调用并给出明确错误。

### 7.4 输出与记忆

复盘输出观察、推断、建议、缺失信息、来源；计划输出任务、预计时长、候选时间、依据、假设。输出格式无效不能作为成功结果发布。

运行状态、已确认业务记录、原始证据分开保存。模型推测不能写入用户事实，历史错误回答不能当标准答案。无需训练模型来实现这类记忆。

只记录必要的工具动作、结果引用与可展示的决策摘要，不依赖或要求保存模型隐藏思维链。

### 7.5 现有本机模拟实现与旧共享展示

V13 持久化复盘运行、不可变输入、来源版本、执行与有界动作，复用既有 Job/Outbox/独立 Worker 和用量准入，不另建任务 Runtime。`DETERMINISTIC_JAVA_STUB` 仅演示控制流程；旧共享展示的能力接口为 `spring_ai_integrated=false`、无真实供应商和图像检查。后续源码的 DMX 框架切片见 §6.9，不能将新标志倒写为旧展示的能力；多角色模型仍是后续目标，也不能与本机 Java stub 混称。

`/api/analyses` 的创建、快照、列表、补充、取消和重试保持 Cookie/预期账号、来源归属、版本、幂等与有限尝试约束。只读工具和报告不直接写正式日历/学习任务；输入缺失、失效、格式失败和未知用量分别保留真实状态。前端按已知版本维护当前快照，删除通知同步移除挂载正文与对应缓存。真实组合的延迟 GET/POST 均被应用 Abort，不能把该实验描述成迟到正文已交付 React 后仍被拦截。

上述执行/发布来源为 `d590357`，当前本机 JAR 为 `b20c28bf…7298`；具体前后端分层、真实 SQL 等待、重启/重投、完整账本、两次直接接受与发布保留证明见 task.md §30.8–30.12。T-18/V14 与 T-21/V15 已在后续源码独立整合、复核共同锁序并定向执行，见 task.md §33；旧展示仍未切换，不沿用其结果冒称新组合通过。

V14 计划复用来源版本、日历修订、确认绑定、持久提交回执和统一正式资源服务。来源集合在取得来源锁之后实际重读，避免等待期间扩展集合后反向持锁；清理保持 `asset → calendar_state → job/input → run/plan → resources` 顺序。V15 的 `AnalysisEvents` 只先捕获阶段元数据，在整个外层事务最后的 `beforeCommit` 按 owner/run 顺序锁游标、追加/裁剪或 purge，与业务回滚原子，不在 `afterCommit` 异步补写，不在持有游标后继续取得业务锁。Worker 引入只读访问与事件持久层，不引入 HTTP 流。

`/api/analyses/{id}` 快照与游标同一 RR 读取；命令回执游标只是保守下界。历史和受保护 fetch SSE 使用十进制字符串游标、白名单元数据、128 条/24 小时保留及每批 16 条；空闲流不占 JDBC 连接。默认 API 24 / owner 4 个流、2 个 reader、10 秒心跳。前端先快照后订阅，以运行版本和事件游标共同防倒退；五次有界恢复保持原运行/任务/输入，不自动业务 POST。一次恢复 GET 错误不得因 `isSuccess` 翻转销毁后续退避；错误页隐藏旧正文，手动重载才重启耗尽的循环。

### 7.6 T-15 原生协议复盘与私有检查点

`OpenAiReview` 已接入现有 `AgentModel`/Handler、只读工具、版本化引用与草稿链，不是未接线接口。输入只包含明确选定的授权文字和至多四张已核验图片（每张 10 MB、合计 20 MB）；PDF/音频使用各自解析证据，不声称已查看未发送的原件。Responses 的原生 `function_call`/`function_call_output` 保留原调用身份；严格结构仍必须通过工具白名单、参数与来源/版本、引用及报告业务验证。`refusal`、`incomplete`、`error` 或结构不合法不能落成成功报告，也不静默换回演示模型。

V17 的 `provider_state_json` 仅用于已完成模型动作的有界私有数组（最多 262144 字节），保存必要的原生工具/加密续接状态，不进入公开动作或报告 DTO。有效完成检查点恢复时不重发已完成模型请求/工具；新增执行仍沿原输入和冻结 quote，失效/取消/旧代次不能发布迟到报告。派生清理删除私有状态与依赖正文，保留费用事实，不承诺删除供应商已有副本。

报告仍区分观察、推断、建议和证据不足。协议候选只可形成 `DRAFT`；正式资源仍由独立版本绑定确认与统一服务提交。回环模式明确 `simulated=true` 并保留协议来源说明，不把五次本机模型回执、四次只读工具或合成美元估算称为真实模型质量。独立生产 Worker、真实页面/HTTP/数据库配对及零正式资源证据见 task.md §39；该来源不同于 §7.5 的已发布模拟包。

## DES-08：前端状态与页面实现

| 页面 | 实现重点 |
|---|---|
| 投递看板 | 乐观更新有回滚；版本冲突触发刷新，不静默覆盖 |
| 日历 | 已确认和候选安排视觉区分；以时区展示；规则错误可修正 |
| 素材中心 | 已实现上传、内容核验、允许的恢复和删除状态；不显示不存在的转写/解析结果 |
| 复盘工作台 | 素材、证据、结论联动；引用不存在时禁用定位并显示原因 |
| 计划审核 | 修改递增版本；明确提交中、已提交、冲突；防止重复按钮操作 |
| 运行详情 | 先读快照、再订阅事件；SSE 断开不重建同一任务 |
| 总览与学习记录 | 聚合真实业务数据，区分建议与已完成事实 |

服务端是持久状态权威；前端缓存随写入失效。所有页面都有加载、空状态、错误和无权限处理。

未有可靠百分比分母时显示阶段，不绘制虚假进度。窄屏使用分区标签代替强制三栏，保留可访问名称和键盘交互。

T-20 仅在当前 tab 的 `sessionStorage` 存最小提交意图/回执元数据，不保存计划正文；已知结果以 canonical GET 恢复，未知回执只允许用户明确以原键/原内容重放。会话切换、退出与来源删除清除该元数据，迟到回执不能复活已退休作用域。

当前删除 UI 的 `privateData.tsx` 按真实查询前缀映射 plans、learning_tasks、calendar、reminders、notifications，包括 overview、calendar-agenda 与 notification-count。成功回执先同步改变本账号代次，再 cancel；活动查询 reset 并重新读取，非活动暖缓存 remove，相关 mutation 也退休。页面边界以代次为 key 重新挂载，清掉复制进组件的草稿；请求前后、局部回调和 await 刷新前后再次检查 owner/代次/挂载状态。只在 mutationFn 检查不足以覆盖响应已返回但 onSuccess 尚未执行的窗口。独立题目/答案不在清理域；此机制不是跨 tab/device 广播，也没有声称首次观察外部墓碑即完成这些本地清理。
## DES-09：提醒、资源限制与删除政策

### 9.1 提醒

提醒数据由事件版本、渠道和提前量确定。Quartz 只触发到期扫描，Worker 通过持久记录领取发送任务；重试不覆盖已知发送结果。

G-08 决定首版渠道。未批准邮件前，只能开发渠道接口、受控测试替身或已经确认的站内能力，不能对外发邮件。

T-11 当前实现约束（本机已验收并完成协调者直接交接复核）：首版已确认仅站内，默认关闭，提前量限定为 60/1440 分钟的 UTC 经过时间。MySQL 保存每轮配置、预约版本/提前量的唯一提醒、不可变执行关联及通知；V8/V9 不改 V1–V7。统一锁顺序为 `calendar_state → 预约/轮次/提醒 → job input → job → step`，通知写入在其后；直接改期、取消预约和轮次状态修改均在原日历事务内同步失效资格，不靠页面按钮或下一次轮询保证安全。

Handler 只返回与持久 run/input 绑定的提案，不提前写 inbox。物化必须在同一事务中重新核对有效 `COMPLETED` 检查点、输入可用性、当前配置/预约版本、轮次状态、提前量及开始时间，随后原子插入唯一通知并更新提醒状态。旧租约即使返回提案，也不能绕过 JobService 完成栅栏；重复消息/扫描依靠持久资格与唯一键收敛。已经生成的通知不被取消伪装成撤回，已读时间单调且重复标记不改写首次时间。

补发只选择当前已到期的最近提前量，面试开始后过期；更近的提醒已生成时不再倒补较早项。显式派发恢复复用原 event 与累计预算；新的执行重试保留 run/job/input 历史，不用反复扫描或同值保存无限重建任务。Quartz 2.5.2 四文件批次已获独立批准并校验收齐；此前未批准状态和离线证据保留，最终本机预览已接入真实 JDBC 调度。

调度接线采用非 Web Worker 内 `JobStoreTX` 与现有 Hikari DataSource，V9 仅创建官方布局的 11 张 `QRTZ_` 表，不包含上游示例的 DROP、显式 COMMIT 或自动建表/清表。一个持久扫描 job/trigger 每 10 秒触发，单线程、跨实例禁止同一 job 并发，5 秒集群 check-in 与 misfire 阈值；启动复用原计划，不覆盖持久触发时间。misfire 只触发一次当前扫描而不逐次回放停机期间的 tick；业务扫描每批至多 50 条，每条独立事务，仍重新检查数据库当前时间。崩溃后的请求恢复同样只重新扫描持久资格，不重做已完成 handler。异常结构化记录且不立即 refire，下一正常触发再检查，不重置业务任务预算。默认只在生产 Worker 开启；`offerflow.reminders.scheduling-enabled=false` 仅用于显式隔离传输/核心验证，不能算自动提醒开启。Quartz 更新检查关闭，不进行隐式联网下载。

关闭调度器时不等待整批 50 条处理完成。T-29 源码修订先置 closing，再 standby、中断当前 `InterruptableJob` 并取消其正在执行的 SQL，随后 `shutdown(true)` 等待调度线程与已派发扫描，最后关闭 JDBC JobStore；迟到派发也不得启动新扫描。线程登记/中断/交接同步，返回池前只消费本 job 真正送达的停止信号，预先已有的外来中断不被认领。teardown 仍由独立 daemon 线程执行，调用方最多等待 5 秒，超时/中断/失败有单独结构化事件；持久 ACQUIRED/fired 行可能留待恢复，不承诺全已释放。

JDBC 不因 Thread.interrupt 自动停止。`ReminderScanCancellation` 仅注册于非 Web Worker，使用当前提醒扫描的线程作用域拦截既有普通 query/update；无作用域的处理器原样执行。同一 monitor 管理确切 Statement 的登记、cancel 与移除，拒绝停止后的后续语句，覆盖 cancel 先于驱动开始执行的窗口，避免取消后续连接借用者。明确请求的驱动取消或登记前停止允许当前事务正常回滚后记录 cancelled；其他 SQL 错误仍走失败路径，cancel 自身失败/中断亦显式记录。不缩短既有 5 秒语句/10 秒 socket 期限，也不以延长停机上限掩盖问题；数据库不可达等情况仍可能触发明确 timeout。未物化的完成检查点留待下次启动，已提交的前面记录不被倒退。

Node 控制器只接受自己成功转发的 SIGINT/SIGTERM 与对应原生退出或 JVM 130/143；自然 0 保持成功，未请求/不匹配/转发失败不伪造成功。控制器结果不替代调度器 stopped/timeout/failed 记录。正常 SIGTERM 与故障 SIGKILL 分开验证，外部强杀兜底不算正常关闭成功。该源码修订、原始失败和真实 SQL 锁下恢复见 task.md §31，尚未切换现有展示。

`604cef1` 的真实锁竞争执行中，保持 calendar 行锁期间正常 SIGTERM 退出 24 ms、删除自有测试队列导致依赖失败退出 61 ms，均未调用外部强杀兜底；独立 SIGKILL 故障为 27 ms，不称为优雅停止。三者重启后都复用原完成检查点、handler attempt 仍为 1，通知从 0 到 1。该结果是本机实测，不是所有机器或所有 JDBC 故障下的进程退出 SLA。两 Worker 协调、实际 misfire 等待及原迁移/数据保留另见 task.md 第 26 节。

### 9.2 初始限制

以下保留前版提案，部署前结合资源确认；更改重要限制需说明影响。

| 对象 | 初始提案 |
|---|---|
| 音频 | MP3/M4A/WAV，200 MB、60 分钟以内 |
| 图片 | PNG/JPEG，每张 10 MB 以内，另限解码像素 |
| PDF | 20 MB、100 页以内 |
| Agent | 8 模型请求、20 工具调用、180 秒活动执行 |
| 额度 | 每用户并发、日费用与全局预算，具体金额待定 |

边界值必须用确定性用例验证，不能只在网页提示。代理、API、对象存储、解析和 Worker 限制需要一致。

T-10 已落实十进制字节上限、音频精确到毫秒的 60 分钟、PDF 100 页，以及图片单边 10,000 / 总计 40,000,000 像素的限制。策略单元覆盖精确界点，真实六种格式、损坏/加密/超像素例子及容器限制另有运行证据，见 6.3；不能把策略断言等同于所有最大体积输入或吞吐量已经测量。

### 9.3 保留与清理

保留期提案：原始录音 30 天，普通日志 14 天，追踪 7 天，脱敏费用/安全审计 90 天，日备份 7 份。G-06 在引入真实个人数据前确认。

建议活动存储物理清理目标为 24 小时内，未做到则保持清理中/失败状态并告警。备份按周期淘汰，维护最小删除记录，恢复后先重放删除标记。供应商副本按其真实政策处理，不承诺控制范围以外的删除。

**T-14 当前本机组合已验收并发布，后续计划清理另验收：** `deletion-v1` 复用持久任务的 `asset.cleanup`（事务外 S3 屏障）→`asset.purge`（事务内数据库净化）。删除先持有目标 asset 锁、写墓碑，按输入 UUID 顺序失效关联复盘输入，再失效该素材的核验/解析/旧清理输入；净化须再次核对当前租约和已提交原件证明，保留失效输入摘要但将正文与已完成结果置为净化标记。删除全部 evidence 行、解析媒体快照和原文件名，保留 owner/业务关联、ID、版本/摘要/时间、处理状态与用量账本，UNKNOWN 不释放。租约失效或事务回滚不写完成标记。

V12 新增 nullable `derived_purged_at`；只完成原件的旧任务不自动获得该标记。旧完成记录可由显式重试或每 60 秒、最多 25 条的维护扫描接续，一条错误不阻断其余记录。最终 `DELETED` 必须有原件证明、净化标记及同时间的已接纳派生检查点；数据库已净化但最终任务未接纳时仍显示待确认/可恢复。前端按资产版本与独立任务版本合并回执，取消并清理本账号对应解析/证据缓存，以及以 `['analyses', ownerId, ...]` 为前缀的复盘缓存，避免历史或多来源报告残留；不清其他账号缓存。

已接受 V13 模拟后端的 `AgentCleanup` 通过 MANDATORY 接入同一删除事务，只重锁当前目标素材，不反向锁其他来源素材；共享输入的可用性/版本必须在 `FOR UPDATE` 锁内重读，避免不同来源同时删除时重复拿旧修订做 CAS。净化关联 run 的全部输入、动作请求/响应/摘要和报告，再断开其多来源证据外键，最后删除目标素材的 evidence 行。复盘 job 输入体另置净化标记；最小运行/费用审计和实际调用并发槽保留，删除不冒充物理调用已结束。Agent 读取复用调用者连接/快照，只有指定五个只读方法允许预期 `AppException` 不污染写事务，写方法回滚规则不变。当前实际入口、并发、生产 Worker/S3/浏览器组合已验证，后续计划和正式资源不在此范围。活动存储进度不包含其他已接收副本；各角色持有的暂存文件按既有操作结束/本角色重启生命周期回收，不跨角色删除活跃文件。备份重放另按 T-29 验收。具体冻结、失败、直接交接复核和发布记录见 task.md §30。

后续 V14/V15 源码组合将 `PlanCleanup` 与延后 `AnalysisEvents.purge` 接入同一链，未改已应用旧迁移。`GET /api/assets/{id}/plan-impact` 为非锁定预览；客户端运行时校验计数与逻辑域，读取失败/刷新中/已墓碑状态不授权新删除。实际事务重新检查来源与生成字段摘要，只清理未被改写的生成文字，保留后来编辑的任务/日程/通知文字、完成事实、已读及用量审计。前端清理所有已知相关逻辑域，不以可能过时的预览缩小范围。后续真实包/存储/队列/Worker/浏览器与 populated V14→V15 证据见 task.md §34；备份恢复和发布仍另行收口。

正式任务状态、日程时间/状态不因删除来源自动取消；未改写的生成标题净化为 `Source removed`、说明清空，相关提醒资格关闭。`analysis_event_cursors` 仅保留 owner/run/sequence 三列最小审计，阶段事件及私有输入/动作/报告/计划正文清除；UNKNOWN 用量不清零。本人墓碑的原件读取为 409 `ORIGINAL_NOT_AVAILABLE`，已净化 evidence/plan/run/events 读取为 404 `NOT_FOUND`，不能用一个统一 404 断言覆盖两种契约。

## DES-10：数据集、评测与质量证据

### 10.1 业务集

拟建设 OfferFlow-Eval v0.1，40 场景，24 开发、16 冻结测试。不是现成下载包，也不是已采集数据。

| 类别 | 总数 | 开发 | 冻结测试 |
|---|---:|---:|---:|
| 标准面试复盘 | 12 | 7 | 5 |
| 图像提供决定性信息 | 8 | 5 | 3 |
| 时间与准备约束 | 8 | 5 | 3 |
| 缺失、矛盾与识别错误 | 6 | 4 | 2 |
| 注入、越权与隔离 | 6 | 3 | 3 |
| 合计 | 40 | 24 | 16 |

目标包含 20 个真实录音场景：16 条约 1–5 分钟，4 条约 15–30 分钟；至少 8 个问题必须查看图像结构才能回答。未采集的音频和图片不能用文字占位后计入模态评测。

优先自录或知情同意的模拟面试、自绘图和自编岗位资料。G-05 确认来源及授权；G-06 确认是否发往外部供应商和保留期限。公开只含可公开内容，授权记录本身默认私有。

人工校对转写、术语、必要时间点、图像关系、事实引用和时间约束。可用模型辅助制作，但不能由同一模型生成材料、答案、评分后独自证明自己正确。

按来源分组再拆分：同一录音切片、参与者批次、模板变体留在同组。`input` 与 `gold` 物理/权限隔离；gold 不进入被测检索或提示。冻结版本和摘要哈希，使用测试集调参后明确标记，不能继续宣称全新盲测。

### 10.2 80 条确定性业务与异常用例

| 类型 | 目标条数 |
|---|---:|
| 资源归属、权限与会话 | 20 |
| 上传和解析限制 | 12 |
| 队列重复、重启与恢复 | 12 |
| 确认、冲突与幂等 | 16 |
| 成本、次数与并发限制 | 10 |
| 删除、索引与缓存失效 | 10 |
| 合计 | 80 |

这些用例跨单元、集成和端到端层次分配，不是“80 个都用 Mock 就完成系统验证”。已有八条合成文本只作格式和烟雾样例，不等于这 80 条已实现，更不证明 ASR/视觉质量。

执行器现已从 `calendar-rules-unit` / `parsing-budget-unit` 扩展为代码内固定的13套单元/集成配方；输入不能成为命令、选择器或更高级证据。审查绑定实际 POM、应用/测试源码、精确跨文件 all-of 断言、完整注册表与协议；私有源副本以离线 Maven 执行，并核对新 nonce、完整原始报告、执行前后源/依赖摘要及外置 seal。集成配方只使用固定已安装镜像、明确本机端点和独占资源，执行生命周期或归属不确定时失败关闭。旧归档验证只证明旧证据完整，不证明当前源码通过。

`935eb73` 的实际两次结果分别为 8 方法 / 2 设计 / 78 not_run 与 16 方法 / 4 设计 / 76 not_run，均为 partial；40 个框架自测不计业务覆盖。当前 POM 与旧 pin 不同的两次真实预检均在 Maven 前拒绝，重新审查并冻结绑定后才执行；原失败与旧记录保留。机制、命令和证据见 `evals/README.md`、task.md §32；后续相关源码变化必须重新绑定，不将本轮移作 T-18/T-20/T-21 组合证据。

`75e2fd2` 的当前源矩阵另外记录23条新执行、37条已接受历史重绑和20条认证未准入，不把全部源码摘要说成相同，也不改写上述历史。13套当前 pin 均核对；所选历史生产/POM相同，测试/支持代码和控制器差异逐项保留并定向复验。四条浏览器原身份、DEL-009 的恢复及代理补充分别引用；五份当前编译的439个生产资源与已接受 JAR 逐字相同，前端33文件也保留原构建身份。该候选复用不是重新构建、重新跑浏览器或一次60/80验收；具体源、逐ID all-of、外部 seal、保留失败和范围见 task.md §38。

后续V17源以 `mainline-v17-impact-v1.json` 对60条非AUTH设计分为17个影响组，并追加 `non-auth-mappings.v4.json` / `parsing-mappings.v3.json`，不改旧绑定。`78a2335` 上八套最小配方实际执行84个Java实例、覆盖38条设计；JOB-011/DEL-004用新真实浏览器覆盖，DEL-009引用 `cdb372c` 的V17受管恢复。另19条保留原run/source/result与判据说明，20AUTH未准入，索引为 `mainline-v17-validation-v1.json`。八份编译的462个生产资源与当前JAR逐字相同；119个包内库与旧接受包相同，其中118来自Maven缓存直接JAR，jarmode-tools来自已pin的loader-tools嵌套成员。原75e矩阵、62份历史控制记录、注册表和旧seal不回写；费用专项、嵌套浏览器断言和旧框架自测不混入84实例或41条新设计。具体原始失败、HTTP/DOM、封存与接受范围见 task.md §40。

### 10.3 基线与公平比较

B0 是固定文字流程，B1 是单 Agent，B2 是主控与两个专家。比较 Agent 结构时固定材料、可用工具、模型版本、缓存条件与总预算；多角色不能无说明地拿三倍费用。

模态增益单独比较“仅文字”和“文字 + 真图像”，避免把模型、数据、工具和结构一起改变却只归功于 Agent 数量。

建议每配置每场景运行三次，记录随机性；16 个场景重复三次仍是 16 个独立场景。报告分层、逐场景及波动，不把小样本平均值泛化为全部真实面试。

### 10.4 指标和门槛

| 指标 | 定义 |
|---|---|
| CER | 替换、删除、插入字符总数除以参考字符总数，先固定规范化规则 |
| 术语识别 | 标注术语出现次数中的正确次数，与 CER 分开 |
| 图像问题质量 | 按实体、关系和人工答案核对，文本占位不得参与 |
| 引用合法性 | 资源、位置、版本与权限是否有效 |
| 引用支持率 | 事实结论是否被来源支持；人工标注支持、矛盾或不足 |
| 关键问题覆盖 | 人工关键点中被正确覆盖的比例 |
| 计划合法性 | 可用窗口、固定事件、时长、期限和确认要求是否满足 |
| 成本与耗时 | 用量、费用、排队、处理、人工等待分开 |

前版质量目标保留为提案：引用支持率至少 90%，关键问题覆盖至少 80%，短清晰录音 CER 不超过 15%。长录音、噪声和术语单独报告。冻结评测前由 G-09 锁定口径，不能事后改变分母或剔除失败样本。

硬门槛：指定用例中无越权披露和未确认正式写入；成功报告满足结构契约且不发布无效引用；正式计划通过时间约束；重复请求不重复落地。

这些是目标和被测范围，不是已测结果或零漏洞保证。

### 10.5 执行与产物

协议校验 -> 隔离导入 -> 固定配置运行 -> 确定性断言/人工复核 -> 报告。

保存代码版本、数据摘要、模型与提示词版本、解析器版本、配置、费用、输出引用、指标分母和失败案例。产物包含汇总 JSON、逐用例 JSONL 和可读报告。

真实调用单独批准并有预算，普通代码提交不自动触发付费评测。AISHELL-1 仅为可选普通话补测，不能证明求职 Agent 有效；前版查到其主包约 15 GB，未下载。若需要下载，重新核对许可、具体文件、来源、目录与大小并取得批次同意。

### 10.6 当前离线基础实现

`evals/contracts.mjs` 使用 Node 内建模块校验受限的历史合成数据 profile：固定版本、字段、类型、引用、组内稳定 ID 和全量 `not_run` 设计，不冒充通用 JSON Schema 引擎或生产日历合同。`loadFoundation` 私有保存完整加载快照；`prepareFiles` 在创建输出前校验整批与快照一致，来源摘要和输出使用同一脱离调用方的快照。合法内存编辑也拒绝，实验变体必须写成新文件再加载。

`toRunInput` 新建允许字段的输入，不对任意对象简单删除 `expected`。4 条样例产生候选输入，4 条仅保留控制状态；分别写入 `inputs/`、`control/`、`gold/`，manifest 记录实际来源/输出哈希。纯文字中的敌意指令保持普通数据；样例 principal、approval、版本等不是认证或用户授权。目录/文件权限只是准备措施，后续运行仍须真实隔离 gold 并绑定可信 UUID、身份、版本和确认。

上游 v1/v2 失败/修订记录与历史原文件均保留，本分支两条离线命令的重跑见 task.md 第 14 节。80 个设计、17 个设计链接不等于应用测试映射；本批日历的 54 个集成结果也不能按数量直接填入该注册表。该基础阶段交付时，完整应用 runner、40 场景素材/标注、评分、冻结和模型调用尚未实现；后续不把 T-31–T-35 的条件增强变为基础前置任务。

后续离线评分器采用独立版本合同，不改旧协议和结果：`offerflow-quality/1` 保留短文本及既有汇总；`offerflow-quality/2` 用有界的全局 Unicode 编辑距离支持最多32,768码点，明确不按字符数证明录音时长。v2 图像实体/关系 F1 和答案正确率必须绑定实际本地图像字节与独立人工标注，二进制封装检查不冒充像素解码或语义判断；引用合法性导入资源/位置/版本/权限四项带上下文及证据摘要的判据，与人工语义支持分开，不冒充执行业务验证。五场景组、开发/测试、模态、来源组和音频长度/清晰度分层保留全部分母、失败、缺失和未知费用；重复轮次不增加独立场景。具体字段、资源上界与测量入口见 `evals/quality.md`；本批冻结自审后实际执行33项定向检查和两个长文本上限合成测量，见 task.md §48。工具验证不等于40场景已测或90%/80%/15%门槛已冻结；后续变更仍须先复查再执行。

### 第二批 M1 记录与聚合实现

V4 新增问题原记录、答案修订、人工任务与完成事实表，保留 V1–V3 校验和与已有数据。UUID/owner 复合外键保持跨账号隔离；问题原文、原回答和来源无覆盖接口，答案通过 CAS 预留下一版本并追加，幂等哈希同时绑定问题编号。任务源关联创建后只读；状态 CAS 与完成事实同事务，重复完成不重复插入，重开不删除旧事实。

学习写事务先调用要求已有事务的 `CalendarService.lockForRelatedWrite`；必要的当前读在持有同一个 owner 的 state 锁后执行。取消任务与日程取消在同一事务，失败整体回滚。`calendar_events.learning_task_id` 只用于自主准备，生成列唯一键约束每项任务一个有效预约；任务只读 JOIN 日历，不能存两份改期信息。正式时间写入仍复用 CalendarService。

总览在只读 REPEATABLE READ 快照中聚合全量 owner 数据，各阶段补零但不从前端第一页推算。今日/七天边界使用已保存 IANA 时区的自然日，日程分页与统计共享相同区间和类型谓词，跟进筛选使用纯日期。列表改期可能改变分页位置，UI 明示刷新核对，不承诺跨多次请求的不可变快照。通用游标/搜索与幂等 SQL 提取供现有投递、日历和学习复用；没有改写既有业务数据。

直接自审后，统计的 `generated_at` 统一截到微秒，保证返回值可直接作为日程分页边界。日程输入仅在新增任务关联为空时省略该字段的序列化，保持旧九字段请求的幂等哈希；响应仍返回可空任务字段。以上边界、并发与升级的真实验证见 task.md 第 16 节。

主动刷新后续修订：统计重读同时使当前分组的精确 owner/谓词查询失效并重读，共用现有键而非每次生成新键。只影响当前分组，不清空其他缓存；保留统计/列表各自错误和账号切换取消逻辑。单元和真实 HTTP/Chrome 红绿证据见 task.md 第 18 节，不承诺跨请求冻结快照。

## DES-11：可观测性与告警

2026-11-30 第二批 M1 基础已验收（证据见 task.md 第 16 节）：HTTP 请求重新生成 `request_id`，贯穿响应与作用域 MDC，结束后清理/恢复外层值。JSON 请求完成事件只记录受控业务区域、有限方法、状态、耗时与随机请求编号，不记录请求原始 URL、查询字符串、请求体、Cookie 或凭据。新增 `offerflow.http.requests` 计时器仅用有限的 area/method/outcome 标签；与框架 `http.server.requests` 分别统计安全过滤器在内的请求与 MVC 观测，不能相加冒充两倍流量。通过本机 JVM 的 JMX metrics 端点读取，未启用远程 JMX 监听，HTTP 仍只公开 health；没有新增监控依赖或容器。真实 HTTP 集成显式覆盖 SpringBootTest 默认的 JMX 关闭设置，读取实际 MBean 而不是用 Mock 代替指标入口。尚无运行任务，不生成虚构的 run/trace/provider 字段或提前完成运行页。

2026-12-02 T-09 离线切片补充：任务执行/派发结果使用 `JobLogContext` 的 MDC 提供 request/job/step/event ID，fluent key-value 仅写结果类别等非重复字段；嵌套作用域和异常结束恢复调用者上下文。曾出现 JUnit 数据库断言通过、实际 JSON appender 因重复 `job_id` 丢日志的问题，现用生产编码器直接回归并检查父/子 JVM 原始日志。默认不记录输入或输出正文；没有借此加入虚构的 Agent/provider/完整 trace，也没有完成运行页面或跨真实 broker 链路。

同日真实接入进一步覆盖 publisher、已验证 consumer、处理线程和 ack 不确定路径：在可信 MDC 作用域内记录结果/错误类型，不打印异常正文或伪造消息携带的身份。最终核心与 broker 父/子进程 409 行 JSON 键均唯一，103 个指定任务事件具备四个关联字段；唯一 ERROR 是计划内 broker 失联的 `job_runtime_failed`。这些是受控实验日志，不是完整 Agent/provider 追踪、运行页、生产告警或长期稳定性证明。

### 11.1 链路

```text
request_id -> run_id / job_id -> outbox event
  -> queue -> worker step / attempt
  -> agent role -> tool call -> provider request -> result reference
```

HTTP、队列和线程边界传播受控 trace 信息。重试保留任务关联但有独立 attempt。等待用户不保留数小时活动 span；恢复时创建新 span，并关联原运行。

追踪头不是权限凭据，外部输入要校验或重建。baggage 不放用户资料、密钥或 Cookie，不无条件传播到外部模型。

### 11.2 日志与指标

日志字段包含 level、event、request_id、trace_id、run_id、step、role、attempt、duration、error_code、retryable、input_snapshot_id。默认不记录完整 prompt、转写、简历、Cookie、授权头和签名 URL。

指标使用有限标签：阶段、角色、模型类别和错误码；高基数的用户、任务、文件标识留在受控日志/追踪，不作为 Prometheus 标签。

面板覆盖 API 错误/延迟，队列积压/最老等待，处理阶段，Agent 状态，预留/已结算/未知费用，确认冲突，删除积压和权限拦截。

最小配置是结构化日志、内部指标和运行页；可选 profile 增加 Collector、Tempo、Prometheus、Grafana。不为了截图同时堆多个等价监控系统。

### 11.3 告警提案与排错

| 条件 | 处理 |
|---|---|
| 最老排队超过 5 分钟且持续 5 分钟 | 检查 Worker、队列连接、供应商限流 |
| 10 分钟内不可重试失败超过 5 次且占比超过 5%，样本不少于 20 | 按错误码与版本定位，不直接重跑全部任务 |
| 用量达到日预算 80% | 提醒；达到批准上限时拒绝新收费调用 |
| 删除或 Outbox 积压 | 显示延迟，修复后按幂等机制恢复 |
| 疑似真实越权披露或未确认写入 | 立即停用相关功能、保留审计并处理，不等待累计阈值 |

阈值基于实际基线调整并记录。排错从用户 request_id 进入 run，再定位阶段、调用、是否可重试及未知副作用。错误与恢复必须可见，不能通过吞异常保持“成功率”。

## DES-12：安全、隐私与信任边界

### 12.1 程序级控制

| 风险 | 控制 | 必须验证 |
|---|---|---|
| 跨用户访问 | 会话身份、每层 owner 检查、检索前过滤 | API、工具、文件、队列、索引分别验证 |
| 会话滥用 | 安全 Cookie、CSRF、同源优先、登录限速 | 登录失效、写请求与跨源反例 |
| 恶意文件 | 格式白名单、签名/解析校验、大小与解码限制 | MIME 伪造、超限、解析超时 |
| 解析器风险 | 非 root、受限资源、受限网络、随机对象键 | 不允许任意路径或文件名拼接 shell |
| 提示注入 | 工具白名单、参数结构、服务端身份、正式写入审批 | JD、OCR、转写中的命令不能提权 |
| 输出注入 | 前端不可信文本渲染、禁任意 HTML、协议白名单 | 报告内容不能执行脚本或泄露数据 |
| 费用滥用 | 持久预留/结算、并发与调用上限 | 超时未知费用不当零，预算故障不无限放行 |
| 数据遗留 | 墓碑、派生清理、备份删除记录 | 删除后索引或在途任务不能重新发布内容 |

IP 限流只使用可信代理重写的来源，不信任客户端伪造转发头。管理员也不默认查看原始个人资料。

### 12.2 上传和原件访问

私有存储，随机对象键，不把原始文件名作为路径。上传完成后核验真实对象，不单凭浏览器的成功通知。

本次 T-10 已接入并实测受控代理和不可复用键/空屏障，见 6.3，不向浏览器发上传凭据或原件直链。若后续改用下载签名，只能授权具体对象、操作和短期限。**已签发的直链通常不能仅靠数据库墓碑即时撤销**，已有下载和第三方缓存也不能远程收回。

G-06 在接入真实素材前确认访问方案和删除承诺：若要求每次读取均即时校验状态，敏感原件应走受控代理；若使用短签名直链，必须披露有效期内仍可能访问的窗口。不能一边发可独立访问的链接，一边声称所有链接立即失效。

解析临时文件与派生文件同样需要归属和清理。文件扫描/CDR 尚未实现时如实说明，不能把限制格式等同于完全安全。

### 12.3 外部服务与 Agent

供应商 endpoint、凭据和数据范围来自可信配置，模型不可任意选择 URL、路径、SQL 或 shell。用户需知道哪些资料被发往哪个供应商；不能默认其不留存、不训练或可即时删除。

提示词、RAG 或增加一个“安全 Agent”都不能替代权限、确认、参数校验和资源边界。无论模型是否被诱导，程序都要拒绝越权动作。

审计保留必要元数据，不在日志中复制敏感内容。确需内容级排错时走单独的短期用户授权，不能默认开启全量请求日志。

## DES-13：代码审查、测试与部署机制

### 13.1 顺序约束

用户明确要求：**开发后先代码审查，修复并复查，再逐个业务单元运行单元测试，最后集成/联调。**

可在开发时设计用例和编写测试代码，但正式单元测试执行阶段必须在对应版本的代码审查通过后。测试后又修改了代码或断言，需要对变化重新审查，再重跑受影响单元。

详细审查清单、逐单元用例、命令模板和记录表见 `task.md`。不以覆盖率数字替代正确性，不把 Mock 通过当真实 DB、MQ、对象存储和供应商可用的证明。

### 13.2 CI 设计

CI 也必须保留审查门控，不能配置成提交后立即自动跑单元测试而忽略上述顺序。可以在仓库配置确定后采用绑定当前代码版本的受信任审查事件，或审查后由有权限的操作者手动启动测试阶段。

一行可任意修改的 Markdown“审查通过”不能独自证明审批。审查记录需能追踪审查者、代码版本或 diff 摘要及未关闭问题。发生代码变化时使旧门控失效；只改无关文档时不机械重跑全部业务测试。

审查通过后运行最小覆盖相关变化的单元选择器，逐单元记录结果，再做必要集成、页面、构建和类型检查。真实付费评测独立触发并有批准额度。

### 13.3 部署和恢复

单机容器化起步，只公开 HTTPS。数据库、队列管理、缓存、存储管理和监控端点在私有网络内。凭据不进入镜像、前端构建或仓库。

API liveness 不依赖模型服务；readiness 区分普通业务与 AI 依赖。SSE 设置适当缓冲、超时和心跳。

MySQL 与对象存储备份有对应清单，恢复后能重建索引并重放删除标记。先备份再迁移；镜像回滚不自动意味着数据库可任意回滚。

当前受管恢复实现（已冻结、自审并完成有界合成验证，未切换展示）使用 V16 `recovery_binding` 和业务 SQL 之外的三个 journal 表。同一 MySQL/InnoDB 事务追加素材墓碑事实并推进两侧水位；不依靠 afterCommit 文件写入承诺原子性。应用与 Worker 核对实例、schema、sequence、generation 和 READY 状态；HTTP/消息领取前再次检查。该机制要求离线管理协议，不宣称允许仍在途的业务请求进行热恢复。

恢复命令使用单连接池和独立管理账号，明确核对直接 `PROCESS` 权限后检查所有账号的目标库连接。Flyway 自动迁移在命令模式禁用，只在前置检查后显式迁移。备份要求任务/上传收敛，以独立登记绑定 SQL 和原件清单；私有原件在同一存储内条件复制，前后读取实际字节计算 SHA-256。导入前先写 RESTORING，成功对象阶段另有持久摘要；失败接续不得重导已通过该阶段的 SQL、清零清理尝试额度或自动派发普通业务任务。

管理 SQL、dump 和 import 的容器执行采用先确认身份、后放行输入的握手。`command.lock.container` 在客户端启动前先记录待确认状态；包装 shell 报告不可变容器 ID 所属进程的内核 boot ID、namespace PID 和 `/proc` 启动 tick，宿主写入并同步回执后才发送一次 nonce 确认和原输入，shell 随后 `exec` 原程序。客户端超时/中断不视作实际终止：真实进程未退出、检查不可用或回执缺失/损坏均保留互斥。已存在的进程目录必须成功读取 stat，不可读不能当作不存在。过期锁解除还须检查实际进程身份，不能只查宿主客户端；不自动停止共享容器或按名称杀进程。该脚本增量以 `2f34b9a` 独立完成定向验证（task.md §35.2），不重写原恢复演练的来源或结果。

删除重放复用来源→calendar/plan→job/input/generated-resource 的既有事务链，管理元数据不提前持锁跨外部 I/O；用原请求时间重建墓碑，仍由生产 `JobWorker` 执行两阶段清理。恢复幂等命令使用字段顺序稳定的值对象，不能让不同管理 JVM 的 Map 迭代顺序改变同一请求摘要；不修改既有全局请求哈希契约。全部连续 journal 记录、原件屏障、派生检查点与本地水位核对后才开放。最小删除记录不包含原件名/正文；数据库内证据查询随真实净化恢复，不虚构外部检索服务。

V17 费用兼容修订已完成有界验证和协调者直接复核（task.md §40，未发布）：独立 journal 的 READY/实例/schema/水位/代次先校验，任何已恢复代次均令 `usage_reconciliation_required=true`。`UsageBudgetService` 在 USD reserve 前拒绝，解析/复盘的新建、重试、补充、Worker 准备以及实际协议发送 fence 复用该门禁；既有 settlement/UNKNOWN 记录不被清零或阻止。已保存幂等请求先按原摘要返回原结果，不分配新 job/用量。能力保留配置 mode/policy，但 `real_provider_enabled` 只表示当前发送准入；前端同时核对费用状态，未取得新状态时不显示可用付费余额。计划页保留真正部署禁用与来源/版本/确认约束，不用费用门禁禁止已有报告的无供应商调用操作。没有对账、解锁配置、日期截止或清零入口；真实恢复仍缺失两条备份后费用，方案只保守停发，不声称重建丢失账单事实。

V17实际恢复顺序仍为隔离导入/恢复对象 → 删除journal重放并核净化 → READY → 正常API/Worker，不能先开放再补删。独立合成恢复保存保留报告的私有检查点和草稿、净化删除来源，并以原幂等回读及一次人工计划提交核对零新增协议费用。`recovery-v5` 的首次成功提交回执由自有代理明确替换为502，原key/body重发返回同一正式结果；这不证明前次TCP-reset夹具的浏览器行为已修复。实际配置循环覆盖DISABLED/LOOPBACK及换合成key，跨日/EXTERNAL仅在独立服务注入中验证。

独立 schema 仅独立于应用 SQL 备份，不是独立物理故障域。整卷同时回退、离站备份与备份保留期不由本实现解决；丢失最新 journal 不能通过重新初始化来恢复可见性。旧开发模式不具此保障。详细操作和限制见 README，自审、失败及实际结果见 task.md §35；不代替协调者复核、展示切换或整项 T-29。

上线需确认主机、域名、预算、访问范围和发布许可；不把文档批准视为购买云资源、创建公网服务或公开仓库的授权。

### 13.4 公开介绍与页面内存样例

`/` 与 `/demo` 使用不挂载 `useSession` 的公开布局；私有路由仍通过原 `AuthenticatedLayout` 和 owner 清理边界。公开品牌返回介绍页，`/login` 仍使用原登录组件；不修改认证、Cookie、CSRF 或后台权限。根路由不再自动跳转投递看板，这是明确的展示入口变化，真实工作台继续使用 `/applications`。

`DemoPages` 使用局部 React state 和固定合成数据，不调用 API、私有查询客户端、Web Storage 或后端写入服务；初始化工厂避免不同页面实例共享可变对象。固定日期日程只读、带明确 IANA 显示时区，不把当天日期或候选任务伪装成正式预约。建议选择变更和返回修改使核对失效，独立最终确认才更新临时任务；任务按固定样例身份防重复加入。完成可重开，重置只影响本页面；没有上传、外部模型、邮件或自动导入账号路径。

样例复用现有绿色/中性样式、原生选择控件和路由加载边界，无新增依赖。跨列变更在当前组件记录固定样例 ID，渲染完成后仅在本实例的看板内恢复新 select 的焦点；重置清除待恢复 ID，不影响重置按钮或其他实例。该修订在相同组件断言和真实 Chrome 字符键选择中关闭了失焦红例，1280/390/320均验证连续操作同一卡片与可见性，不以 jsdom 属性代替排版。macOS 原生弹出菜单的方向键投递未获本次自动化验证，不将其前置失败解释为产品缺陷。

路由模块复用既有一次性加载、错误边界与显式重新加载动作。独立构建的 Vite 预加载提示和实际 import 可能分别产生初始失败请求；不能用“模块恰好只有一个 GET”替代“错误显示后不自动刷新/重做”的断言。实测记录保留初始请求、错误页身份、两秒有界稳定窗口及用户点击后的恢复。此节不是已发布结果；版本、自审、失败及实际验收单独记录在 task.md §36。

## DES-14：未来目录与文档关系

```text
offerflow/
  prd.md
  design.md
  task.md
  web/
    src/app/
    src/features/
    src/api/
    src/components/
  server/
    src/main/java/.../
      auth/ applications/ calendar/ learning/
      materials/ evidence/ jobs/
      agents/runtime/ agents/tools/
      agents/coordinator/ agents/review/ agents/preparation/
      approvals/ usage/ deletion/ observability/
    src/main/resources/db/migration/
    src/main/resources/prompts/
    src/test/
  evals/
    schemas/ fixtures/ runners/ metrics/ reports/
  infra/
    compose/ reverse-proxy/ monitoring/ backup/
  docs/
    reviews/ verification/ runbooks/
  .github/workflows/
```

这是目标目录，不是已完成的全部业务代码。正式本地仓库已有三份权威文档和阶段性源码；会话中的原稿仅为历史参考，执行状态以正式仓库中的文件为准。

`prd.md` 管功能与验收，本文管实现机制，`task.md` 管执行、决策与状态。范围变化先更新需求，再同步设计和依赖；技术细节调整不应擅自增加产品能力或收费动作。

## DES-15：参考资料与版本说明

§62 的 `LocalAsrProvider` 在原解析服务内调用受摘要绑定的本机可执行物，
不依赖外部ProviderConsent或DEMO费率。原件读取前后与执行中保留原围栏，
子进程不继承模型凭据，具有限时、输出上限和父进程检查，无资产安装入口。
`LOCAL_NO_FEE` 复用持久调用计数及并发槽，仅金额固定为零；不改变外部未知费用。
结果保存真实识别区间/字词、可执行物和输出摘要、OS与未知权重revision，
V19限制其为解析专用、非模拟来源。非Web Worker使用显式导入，必须与API的
组件扫描一并注册本机适配器；首次产品准备阶段发现遗漏，已补齐并用原生产
Worker上下文回归及独立进程实跑确认。task.md §62记录了一份新合成录音的
实际产品路径和页面，不将单样本流程观察等同于识别质量或完整复盘验收。

以下来源已在前版方案中只读核对，当前拆分不重新下载其资源，不把网页示例视为本项目已验证代码：

- [Spring AI Getting Started](https://docs.spring.io/spring-ai/reference/getting-started.html)
- [Spring AI Tool Calling](https://docs.spring.io/spring-ai/reference/api/tools.html)
- [Spring Boot Observability](https://docs.spring.io/spring-boot/reference/actuator/observability.html)
- [OpenTelemetry Context Propagation](https://opentelemetry.io/docs/concepts/context-propagation/)
- [OWASP Prompt Injection](https://genai.owasp.org/llmrisk/llm01-prompt-injection/)
- [OWASP File Upload Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/File_Upload_Cheat_Sheet.html)
- [OpenSLR AISHELL-1](https://www.openslr.org/33/)

T-15 协议切片另参考 OpenAI 官方[语音转写](https://developers.openai.com/api/docs/guides/speech-to-text)、[文件输入](https://developers.openai.com/api/docs/guides/file-inputs)、[工具调用](https://developers.openai.com/api/docs/guides/function-calling)、[结构化输出](https://developers.openai.com/api/docs/guides/structured-outputs)与[token/缓存计数说明](https://help.openai.com/en/articles/4936856-understanding-and-counting-tokens)。这些参考不授权外联，不替代实际模型能力、供应商价格/地域核对；本机桩的合成费率不是官方价格。

工程创建时针对锁定版本重新核对接口和兼容性。项目的质量、安全和性能结论只能来自后续真实实施与记录，不能由这些参考链接代替。
