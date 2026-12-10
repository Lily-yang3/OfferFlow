# OfferFlow

**面向应届生与实习求职者的求职管理与面试复盘工作台。**

把分散的岗位进展、面试安排、资料和学习任务串起来：知道下一步做什么，也能追溯每条建议从哪里来。项目同时关注完整的前后端体验，以及并发写入、异步任务、证据版本和人工确认等后端工程问题。

**投递 → 多轮面试与日程 → 素材与证据 → 复盘草稿 → 人工审核确认 → 学习任务与准备日程**

当前交付范围是**合成数据评测与本机展示，不做公网部署**。免登录样例不依赖后端；登录后的工作台使用真实数据库和业务 API。本机实际语音识别与确定性模拟分别标明来源，模拟复盘与计划不代表真实 AI 效果。

维护者当前机器的最新入口是 [本机工作台](http://127.0.0.1:4222/)；旧 `4218/8088`、`4220/8090` 两套入口与数据保留。这个地址不是公共网站，也不是新克隆即有的服务。版本、合成记录、密码文件位置和启停方式见 [本机演示指南](docs/demo-guide.md)。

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

新增解析专用的[本机中文语音识别](docs/local-development.md#可选本机中文语音识别默认关闭)：
默认关闭，只使用 macOS 已安装的 Apple SpeechTranscriber 中文资产，
不下载、不外发、无供应商费用，不用 DEMO 文本替代识别结果。
已用一个新的19.83025秒合成录音走通上传核验、独立Worker实际识别、持久解析、
证据采用及桌面/窄屏页面；误识文字原样保留。定向结果、首次Worker启动失败及修复见
[§62](task.md#62-默认关闭的本机asr产品接入)。这不是识别质量或完整复盘验收；
原临时实例已清理；随后为第三套持久展示，对同一音频仅再识别一次并正常采用证据，
停启同卷后原解析、证据版本与一次调用记录保持不变，见[§63](task.md#63-本机asr持久展示与源码同步)。
新实例无供应商Key、USD/CNY预算0，外部provider和所有Agent关闭；没有自动复盘或正式计划写入。

首个获准的真实文字产品run已执行，但8次业务结构拒绝后按调用上限停止，未产生报告或草稿；2.4元是UNKNOWN预留，不是实扣。失败原件、页面与清理记录见 [task.md §54](task.md#54-首个真实文字产品run结构拒绝与有界停止2026-12-10-utc)，不将该结果标为真实Agent验收通过。

随后已修复DMX的决定分支契约与受控拒绝反馈，见 [task.md §55](task.md#55-dmx-decision契约与拒绝反馈修复2026-12-10-utc)。获准的修复后复测使用一个合成文字场景：第1次模型决定结构通过，但把素材ID当作证据片段ID，工具严格拒绝后终止，没有报告或草稿；0.30元仍为UNKNOWN预留，余下7次未使用，批次关闭。首次8次拒绝的具体字段仍未知，两个失败批次都保留，见 [§58](task.md#58-修复后真实文字产品复测2026-12-10-utc)。

针对已观察到的ID误用，现已明确素材/片段/修订的区别和实际检索返回字段，保持严格校验和工具失败终止；定向离线/回环验证不等于真实模型必然遵守。当时建立的4220保留实例仅启用DEMO，外部provider关闭、无真实Key、人民币预算为0，见 [§59](task.md#59-证据id合同与最新本机展示2026-12-10-utc)。

其后单独获准的一个新run用完7次新增请求：决定结构均通过，但14次字面检索均无匹配，最终因预算上限停止，仍无报告或草稿。与上一run合计8次请求、UNKNOWN预留2.40元，不是实扣或新的调用许可。现已补充字面匹配、空查询浏览及工具回执参数关联的合同说明；真实模型是否改善尚未复测，见 [§60](task.md#60-七次文字复测与空检索合同修复2026-12-10-utc)。

文字评测现有[默认不发送的产品 API 适配入口](evals/README.md#controlled-text-candidate-adapter)：32份文字输入中23份具备明确映射，9份因版本、身份或时间等条件无法忠实表达而阻断，不伪称全部支持。已完成局部离线/回环验证，见 [task.md §56](task.md#56-文字候选产品适配器默认不发送2026-12-10-utc)；32文字收费批次未获准、未执行。40份合成集仍是32文字与8PNG，AI参考不是独立人评，没有报告的实际失败不生成语义质量分数。

另一个55.622秒本机TTS样本已由已安装的Apple SpeechTranscriber完成一次**独立本地ASR**，不是产品上传/Worker链路。新的[显式合成参考评分版本](evals/quality.md#explicit-synthetic-reference-profile)保留其真实误字：对AI原创TTS脚本的CER为33/239（13.81%），事后选定10个诊断术语的出现次数匹配为10/14（71.43%）。这不是独立人评或验收通过；完整资源账本、语义判断仍缺失，也未并入40集，见 [§61](task.md#61-显式合成参考评分与独立本地asr观察2026-12-10-utc)。

修复和适配器接受后，已在同一冻结候选 `be2b952` 上实际通过 **60项非AUTH设计验收**：13组Java执行覆盖55设计、123个原生实例，真实浏览器覆盖4设计，托管恢复覆盖1设计。不是拼接旧41+19结果；源、构建物、失败与修复记录见 [task.md §57](task.md#57-统一冻结候选的60项非auth验收2026-12-10-utc)。该批已获协调者直接复核接受；没有把这60项改记为在后续ID说明源上重跑。AUTH20及完整模型质量仍未完成，公网不在当前交付范围。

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

## 保留的限制

- 真实模型的合成输入复测仍失败；独立本地ASR观察不等于产品ASR/OCR链路已完成，32/40场景输出质量没有完成，不用DEMO或AI参考替代真实结果。
- AUTH20未准入，完整80设计不标为通过；历史60项与本轮定向验证分别绑定执行源。
- 当前只交付本机，不把真人材料、人类独立标注或公网账号列为本次展示的前置条件。若以后开展这些项目，仍须单独明确范围与授权。

当前是可本地体验的持续开发项目，**不声称整个平台已经全部验收完成**。仓库尚未指定开源许可证。
