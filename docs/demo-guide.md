# 维护者本机演示记录

**本文只适用于维护者保留的特定本机候选，不是新克隆教程。** 固定记录、私有配置和 `.cache/` 助手不随 Git 分发；新环境请阅读 [本地开发与运行](local-development.md)。下面的 `localhost` 链接不是公网演示地址，也不保证当前仍在运行。

记录入口：[首页](http://localhost:4218/) · [免登录样例](http://localhost:4218/demo) · [登录](http://localhost:4218/login)。2026-12-06 的恢复与指南已获直接交接复核；2026-12-07 UTC 再次恢复同一候选，原记录、包与数据卷保留，页面及 API/代理重新可用。前端仍来自 `25d90c0`，API/Worker 仍来自 `1c50210`。这是本机合成演示，不是受管数据恢复、真实 AI、公网或完整系统验收。

## 先说清三种能力

| 模式 | 可以展示什么 | 不能代表什么 |
|---|---|---|
| 免登录 `/demo` | 当前页面内存中的看板、预生成建议、两步确认与临时任务；刷新或重新进入后重置 | 不保存到账号，不上传、不调用模型；固定日程不是今天的真实日历 |
| 登录后的持久 DEMO | 真实 API、独立 Worker、数据库、队列与私有存储承载的原记录；刷新、重启后可读取 | 解析与复盘仍是确定性模拟；`DEMO_CREDIT` 不是人民币账单 |
| 尚未启用的真实 AI | 可以讲解受控供应商接线、人工确认与费用门禁 | DMX/OpenAI 均关闭；真实 ASR/OCR/模型质量、完整评测和公网交付尚未完成 |

## 沿原记录只读讲解

先使用本候选的合成账号 `demo-a` 正常登录。密码由本机操作者私下输入，不写入指南、聊天、终端参数或录屏；不要使用仓库根目录的真实私有配置。以下入口只对应这份已保留的合成数据，不应在其他安装中重建同名记录来凑演示。

| 顺序与入口 | 讲解重点 |
|---|---|
| 1. [原投递](http://localhost:4218/applications/5fb95f2f-8f9d-482b-a237-695a75c78151) | `OfferFlow Synthetic Studio` 的面试中投递与已完成轮次是合成业务记录，不是真实求职经历。 |
| 2. [原素材](http://localhost:4218/applications/5fb95f2f-8f9d-482b-a237-695a75c78151/interviews/d02467d7-3419-470d-969b-f5f9a5f96c78/materials) | 查看已核验的 `synthetic-demo.wav` 元数据；从报告的证据链接查看绑定版本。合成音频与模拟证据不代表实际语音识别。 |
| 3. [原模拟复盘](http://localhost:4218/applications/5fb95f2f-8f9d-482b-a237-695a75c78151/interviews/d02467d7-3419-470d-969b-f5f9a5f96c78/analyses/48d91a1f-dd35-40d1-84e6-3d0503e24f9a) | 展开不可变输入、观察/推断/建议、版本化引用与公开动作；不是隐藏推理过程，也不是现在重新生成。 |
| 4. [历史计划及原提交结果](http://localhost:4218/applications/5fb95f2f-8f9d-482b-a237-695a75c78151/interviews/d02467d7-3419-470d-969b-f5f9a5f96c78/analyses/48d91a1f-dd35-40d1-84e6-3d0503e24f9a/plans/ae85216a-d5d7-45a9-94a3-ce68062e93db?confirmation=d185b6be-4f7d-4b5b-bc7f-f44562491e8e&submission=d7a5751e-24dc-4a17-95f0-cb6e85ada292) | 历史计划已提交，原回执为 `COMPLETED`。只有可读取的原回执证明正式资源落地；当前重新校验不是原提交结果。保留链接中的两个编号。 |
| 5. [原任务](http://localhost:4218/learning/tasks/2f3c1cd6-8ce7-4b8d-8063-6115394e731e) / [原准备日程](http://localhost:4218/calendar?event=81e8348b-9c7d-4b68-8cca-9dafeac73d7d) | 仍为一个待开始任务、一个已排期日程、零条完成记录。日程链接会打开当前记录的编辑界面，只看并关闭，不保存或取消。 |

原准备时间是 **2026-12-06 10:00–10:30，Asia/Shanghai**。以后讲解时可能显示 `PLAN_SLOT_EXPIRED`，自身已创建的日程也会参与当前冲突检查；页面明确标注“非原提交结果”，不能据此声称历史提交失败或再次提交。不要为保持“未过期”的画面改期、重种数据或重新生成报告。

这条持久路线不点击上传、解析/复盘重试、纠错保存、确认/提交、任务完成、删除或重置。需要体验可变交互时使用免登录样例；不要把样例清单说成数据库中的正式任务。

## 当前候选的启动、状态与停止

这些是**当前机器保留的本机产物入口**，`.cache/` 不随 Git 分发。已有 Node 24、JDK 25、Docker Desktop 和固定镜像是前置条件；文件、配置、容器或数据卷缺失/归属不符时立即停止核查，不执行初始化、种子、拉取或重新建库。旧共享 `4187/8087` 不在本指南操作范围。

本次恢复后服务以两个 detached 入口保留运行；使用前先查状态，不要重复启动。最新身份为 `processes-1796659067222.json`，由原助手的 `current.json` 指向；不要继续使用12月6日的旧 PID。在仓库根目录用现有 Node 查看运行身份：

```bash
node .cache/verification/demo-recovery-2026-12-06/runtime.mjs status
```

`ready=true` 要求 API、4218 代理、独立 Worker 进程及原基础服务均就绪；首次 `capture` 还核对本次 Worker 的 `job_runtime_ready`。S3 未授权根路径返回预期的 `403 AccessDenied` 是私有存储响应，不是登录失败。连接拒绝表示服务没在监听，不等于原业务提交失败。

只有需要停止时才运行：

```bash
node .cache/verification/demo-recovery-2026-12-06/runtime.mjs stop
```

该入口先核对当前进程指纹、运行归属、原容器 ID 与卷身份，再停止本候选，保留数据卷和合成配置。PID 复用或归属不符会拒绝，不要手工改记录或按进程名杀进程。12 月 5 日的 `stop.mjs` 和 `processes.json` 只作历史记录，不用于当前运行。此次为保留预览没有执行此全栈 `stop` 分支；只读身份/状态分支已实际运行。

12月7日本轮发现的是 API/前端/Worker 已退出、原 MySQL 正常退出但留有失效运行记录；停机发起者未知，不能归因于某个实验或应用缺陷。恢复时只清理原失效记录、启动原 MySQL 容器，在只读事务中确认原账号/投递/轮次存在后才启动 Java；仍健康的 RabbitMQ/S3 没有重启。部分停止不等于需要重建或停掉全部依赖。新诊断、当前指纹副本、只读浏览器结果和截图保存在 `.cache/verification/demo-recovery-2026-12-07/`；旧证据保留。

**完整正常停止后的恢复：** 先用上述入口核对身份；若本候选进程和基础服务都已停止、只留失效记录，可用上述 `stop` 清理后再启动。部分服务仍运行时先诊断，不为清理记录而停掉健康依赖。任何原资源或数据缺失、不符都不是重建许可。在两个独立终端中，各自从仓库根先设置以下变量：

```bash
DEMO="$PWD/.cache/verification/latest-demo-2026-12-05/workspace"
RUN="$PWD/.cache/verification/demo-recovery-2026-12-06"
NODE="$HOME/.nvm/versions/node/v24.14.0/bin/node"
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home
export PATH="$(dirname "$NODE"):/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
umask 077
```

终端 A 复用现有管理入口，任一步失败便停止；不读取根 `.env.app` 或继承供应商环境变量：

```bash
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/jobs.mjs" broker &&
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/assets.mjs" storage &&
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/local.mjs" start
```

API/代理就绪后，在终端 B 启动独立 Worker，保留新日志：

```bash
set -o pipefail
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/jobs.mjs" worker 2>&1 | tee -a "$RUN/worker.log"
```

看到本次 `job_runtime_ready` 后，在另一终端从仓库根记录新身份；旧运行证据不覆盖，后续状态/停止使用新指纹：

```bash
node .cache/verification/demo-recovery-2026-12-06/runtime.mjs capture
node .cache/verification/demo-recovery-2026-12-06/runtime.mjs status
```

手动运行时保持两个终端打开。本次代理实际使用正规 detached 进程保留服务，但没有开机自启、自动重启或关机后可用的承诺；重启 API 后须重新登录。不要把进程重启当成从备份恢复。

## 面试讲解时对应的后端实现

| 主题 | 可核对的实现与边界 |
|---|---|
| Outbox 与幂等 | [JobService](../server/src/main/java/dev/offerflow/jobs/JobService.java) 在事务内保存任务和待派发事件；[OutboxDispatcher](../server/src/main/java/dev/offerflow/jobs/OutboxDispatcher.java) 在事务外发送，[RabbitConsumer](../server/src/main/java/dev/offerflow/jobs/RabbitConsumer.java) 在数据库决策后确认。消息可能重复，有限重试也可能耗尽；不宣称外部副作用恰好一次。 |
| 租约与检查点 | [JobWorker](../server/src/main/java/dev/offerflow/jobs/JobWorker.java) 续租并拒绝失效执行结果；[AgentHandler](../server/src/main/java/dev/offerflow/agents/AgentHandler.java) 持久保存模型/工具动作检查点，未知结果不冒充完成。 |
| 版本化证据 | [EvidenceService](../server/src/main/java/dev/offerflow/evidence/EvidenceService.java) 追加修订并按指定版本读取；报告引用不自动替换成最新文本，人工改字也不把模拟来源变成真实识别。 |
| 人工提交与日历 | [PlanSubmissionService](../server/src/main/java/dev/offerflow/plans/PlanSubmissionService.java) 校验确认、绑定与原幂等意图；[CalendarService](../server/src/main/java/dev/offerflow/calendar/CalendarService.java) 用每用户日历锁、版本和同事务约束统一写入任务相关日程。模型建议不直接落地。 |
| 用量和未知费用 | [UsageBudgetService](../server/src/main/java/dev/offerflow/parsing/UsageBudgetService.java) 区分预留、结算和未知用量；未知不记零，估算不当账单。真实价格与首次收费前条件仍未具备。 |
| 删除与受管恢复 | [AgentCleanup](../server/src/main/java/dev/offerflow/agents/AgentCleanup.java) 使来源失效并清理派生内容；[RecoveryReplay](../server/src/main/java/dev/offerflow/recovery/RecoveryReplay.java) 在受管恢复中重放删除，未完成时不开放恢复门禁。本候选是未受管合成开发库，本轮只恢复进程，没有重做该恢复实验，也不承诺删除供应商副本。 |

更完整的机制与既有验证直接参阅 [design.md](../design.md)、[task.md](../task.md) §43–44、47；不重复造一套需求或性能报告。此前版本已发布到 GitHub，本轮仅作本地恢复与记录，不代表本轮文档已推送或已公网部署；真实调用、原受阻认证专项、完整 80/40 评测和公网发布仍未完成。
