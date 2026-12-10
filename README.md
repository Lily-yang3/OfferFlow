# OfferFlow

**面向应届生与实习求职者的求职管理与面试复盘工作台。**

把分散的岗位进展、面试安排、资料和学习任务串起来：知道下一步做什么，也能追溯每条建议从哪里来。项目同时关注完整的前后端体验，以及并发写入、异步任务、证据版本和人工确认等后端工程问题。

**投递 → 多轮面试与日程 → 素材与证据 → 复盘草稿 → 人工审核确认 → 学习任务与准备日程**

目前提供源码与本地体验，**没有公网在线演示**。免登录样例不依赖后端；登录后的工作台使用真实数据库和业务 API，但解析、复盘与计划的演示结果仍是明确标注的模拟内容，不代表真实 AI 效果。

## 可以用它做什么

| 场景 | 当前能力 |
|---|---|
| 管理投递 | 跟踪投递阶段与多轮面试，保留当次 JD、简历文本快照和跟进日期。 |
| 安排时间 | 周视图与日程列表、明确的显示时区、可用准备窗口；相邻事件可衔接，重叠排期会被拒绝。 |
| 整理资料 | 在完整素材环境中上传、核验和查看私有原件；证据按版本引用，人工纠错保留来源。 |
| 复盘到行动 | 查看模拟复盘及证据，编辑计划草稿；审核、确认后才创建正式任务与日程，可查原提交结果。 |
| 跟踪学习 | 问题与答案修订、学习任务、完成记录和总览；独立 Worker 驱动站内提醒。 |
| 快速体验 | `/demo` 提供可交互的合成看板、建议审核和临时清单，刷新后重置，不读取或修改账号数据。 |

**AI 边界：** Spring AI 已接入受控的 DMX 文本适配路径，OpenAI/DMX 外部调用默认关闭。DMX 仅允许操作员明确批准并绑定费用上界的 `qwen-plus` 文字复盘契约，用户仍须确认本次输入与策略；DMX 的音频及图片/PDF 原件外发保持关闭。实际 DMX 费用仍为 UNKNOWN 并占用预留，不能把响应中的 `cost` 或本机桩价格当账单。[默认关闭配置与受控运行边界](docs/local-development.md#dmxapi-文字复盘契约默认关闭)见开发说明。框架接线、本机协议桩及独立短文本预检，不等于真实 Agent 复盘、语音识别（ASR）或文字识别（OCR）已验证可用。

首个获准的真实文字产品run已执行，但8次业务结构拒绝后按调用上限停止，未产生报告或草稿；2.4元是UNKNOWN预留，不是实扣。失败原件、页面与清理记录见 [task.md §54](task.md#54-首个真实文字产品run结构拒绝与有界停止2026-12-10-utc)，不将该结果标为真实Agent验收通过。

随后已本地修复DMX的决定分支契约与受控拒绝反馈，见 [task.md §55](task.md#55-dmx-decision契约与拒绝反馈修复2026-12-10-utc)。修复仅经离线/回环验证，未新增真实调用；首次实际拒绝的具体字段仍未知，原失败记录不变。

文字评测现有[默认不发送的产品 API 适配入口](evals/README.md#controlled-text-candidate-adapter)：32份文字输入中23份具备明确映射，9份因版本、身份或时间等条件无法忠实表达而阻断，不伪称全部支持。已完成局部离线/回环验证，见 [task.md §56](task.md#56-文字候选产品适配器默认不发送2026-12-10-utc)；合成夹具结果与真实模型实验明确区分，真实复测及文字收费批次仍未获准。

修复和适配器接受后，已在同一冻结候选 `be2b952` 上实际通过 **60项非AUTH设计验收**：13组Java执行覆盖55设计、123个原生实例，真实浏览器覆盖4设计，托管恢复覆盖1设计。不是拼接旧41+19结果；源、构建物、失败与修复记录见 [task.md §57](task.md#57-统一冻结候选的60项非auth验收2026-12-10-utc)。本批已获协调者直接复核接受，未替换已有演示；AUTH20、真实模型质量和公网发布仍不在已完成范围。

## 技术栈

| 层次 | 选型 |
|---|---|
| 前端 | React 19、TypeScript、Vite、React Router、TanStack Query、React Hook Form、Zod |
| API | Java 25、Spring Boot 4.1、Spring Security、MyBatis-Plus、Flyway、OpenAPI |
| 数据与异步 | MySQL 8.4、RabbitMQ、Quartz JDBC、独立 Worker |
| 素材与模型适配 | S3 兼容私有存储（本地 RustFS）、隔离的 FFmpeg/Poppler 核验、Spring AI 2.0 |
| 验证工具 | Vitest、JUnit/Mockito、真实 HTTP/数据库集成用例、Node 脚本测试与离线评测工具 |

具体版本以 [前端依赖](web/package.json) 和 [后端 POM](server/pom.xml) 为准。已有验证按执行版本记录在 [task.md](task.md)，不把历史通过记录当成当前版本的完整验收。

## 架构

后端是模块化单体，不是微服务拼装。API 与 Worker 来自同一后端工程、分别运行；数据库保存业务事实和任务状态，消息队列负责驱动执行。

```mermaid
flowchart LR
    UI["React 工作台"] -->|"REST / Cookie / CSRF"| API["Spring Boot API"]
    API -->|"状态快照 / SSE"| UI
    API -->|"业务事务 + Outbox"| DB[("MySQL")]
    API -->|"受控原件读写"| STORE[("私有 S3 存储")]
    subgraph WORKER["独立 Worker 进程"]
        PUB["Outbox 派发"]
        RUN["任务执行与检查点"]
    end
    DB -->|"待派发事件"| PUB
    PUB -->|"发布"| MQ[("RabbitMQ")]
    MQ -->|"至少一次投递"| RUN
    RUN -->|"租约 / 结果 / 手动确认前的状态持久化"| DB
    RUN -->|"核验与清理"| STORE
    RUN --> VERIFY["无网络媒体核验容器"]
    RUN -.-> MODEL["模型适配层：外部调用关闭"]
```

## 值得展开讲的工程设计

| 问题 | 处理方式与源码入口 |
|---|---|
| 两个请求同时占用同一时段 | [CalendarService](server/src/main/java/dev/offerflow/calendar/CalendarService.java) 统一手动与计划排程写入，持有每用户日历锁后重新检查冲突；结合资源版本，避免静默覆盖。 |
| 数据库提交了，消息却没发出去 | [JobService](server/src/main/java/dev/offerflow/jobs/JobService.java) 同事务保存任务与 Outbox，[OutboxDispatcher](server/src/main/java/dev/offerflow/jobs/OutboxDispatcher.java) 在事务外发送。消息允许重复，不把发布确认当成业务完成。 |
| Worker 中断、重复执行或失去租约 | [JobWorker](server/src/main/java/dev/offerflow/jobs/JobWorker.java) 使用租约代次、续租和持久检查点，拒绝过期执行结果；重试有上限，不承诺外部副作用“恰好一次”。 |
| 建议过时，或用户重复点击提交 | [PlanSubmissionService](server/src/main/java/dev/offerflow/plans/PlanSubmissionService.java) 校验来源、日历版本与确认绑定，幂等保存提交回执；人工确认前不创建正式任务，历史回执与当前校验分开。 |
| 证据改过以后，报告失去依据 | [EvidenceService](server/src/main/java/dev/offerflow/evidence/EvidenceService.java) 追加修订并保留精确版本引用；模拟来源不会因为人工改字就变成真实识别结果。 |
| 费用未知或删除后又恢复旧备份 | [UsageBudgetService](server/src/main/java/dev/offerflow/parsing/UsageBudgetService.java) 区分预留、结算与未知，未知不记零；[RecoveryReplay](server/src/main/java/dev/offerflow/recovery/RecoveryReplay.java) 在受管恢复中先重放删除，再开放数据访问。 |

更多事务边界、失败处理和限制见 [设计文档](design.md)。这些机制是实现选择，不是未经测量的吞吐、模型质量或高可用承诺。

## 本地体验

### 只看前端样例

取得代码后，在仓库根目录使用 **Node.js ≥ 22.22.0** 与 npm：

```bash
# 首次安装会从 npm registry 下载依赖
npm --prefix web ci
npm --prefix web run dev -- --port 5173 --strictPort
```

启动后打开 [本机首页](http://127.0.0.1:5173/) 或 [本机样例](http://127.0.0.1:5173/demo)。这里只使用页面内存，不需要数据库、账号或模型 Key；登录后的功能需要后端。端口被占用时换一个空闲端口，不要停止不属于本项目的服务。

### 使用持久化工作台

按 [本地开发与运行指南](docs/local-development.md) 准备 Java、MySQL、私有配置与构建产物；异步任务还需要 RabbitMQ 和独立 Worker，素材功能另需私有存储与媒体核验环境。

**新克隆不包含依赖、私有配置、数据或媒体核验镜像。** 现有媒体构建入口仍依赖特定工作区的离线清单，尚不是通用安装器；可以先运行投递、日历与学习等手动业务，不能把完整后台流程描述成“一条命令即用”。

## 目录与文档

| 入口 | 内容 |
|---|---|
| [web/](web/) | 页面、交互、API 类型与前端测试 |
| [server/](server/) | 业务模块、迁移、Worker 与后端测试 |
| [api/openapi.yaml](api/openapi.yaml) | API 契约 |
| [scripts/](scripts/) · [ops/](ops/) | 本地资源管理、受管恢复与媒体核验构建 |
| [docs/local-development.md](docs/local-development.md) | 新环境准备、配置、启停、Worker、存储与恢复说明 |
| [docs/demo-guide.md](docs/demo-guide.md) | 维护者既有本机候选的只读演示路线；不是新克隆教程 |
| [prd.md](prd.md) · [design.md](design.md) | 产品范围与系统设计 |
| [task.md](task.md) · [evals/README.md](evals/README.md) | 分阶段实施、失败与修正记录、评测方法和当前覆盖边界 |

## 下一步

- 完成真实模型、ASR/OCR 的能力、适用费率和数据处理验证，再评估实际输出质量；保留人工确认与未知费用保护。
- 补齐尚未完成的认证专项、完整业务场景及模型质量评测，不用模拟结果替代真实质量结论。
- 整理跨机器可复现的完整环境准备，补齐生产会话、HTTPS/代理与运维方案，再推进公网部署。

当前是可本地体验的持续开发项目，**不声称整个平台已经全部验收完成**。仓库尚未指定开源许可证。
