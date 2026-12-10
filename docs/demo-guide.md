# 维护者本机演示记录

**本文只适用于维护者保留的特定本机候选，不是新克隆教程。** 固定记录、私有配置和 `.cache/` 助手不随 Git 分发；新环境请阅读 [本地开发与运行](local-development.md)。下面的 `localhost` 链接不是公网演示地址，也不保证当前仍在运行。

## 最新本机ASR候选（2026-12-10）

[首页](http://127.0.0.1:4222/) · [免登录样例](http://127.0.0.1:4222/demo) · [登录](http://127.0.0.1:4222/login)。
第三套独立实例为 `4222/8092`，保留下面的两套旧展示、九个既有容器及其数据，
没有把新库覆盖到旧库。当前展示合成录音的**实际本机转写与持久证据**，不展示自动复盘成功。

API/独立Worker复用 `9ca587dbaeb9ba78aad66a488d74176cb5c52dd9` 的JAR：
`934a8742159266c0ea556fd312e70d2905126ab3fb950c1325afb2720346b850`。
前端35文件来自 `81465984f450c71e65ce1b9a5e19446c8dc700b8`，只更新首页来源边界与仓库说明，
没有改变解析流程。原生可执行物复用§62的已验证版本，源码未变。
本轮五个定向前端测试、类型检查、构建和真实页面结果见[task §63](../task.md#63-本机asr持久展示与源码同步)；
旧60项仍绑定原冻结源，不改称在本轮重跑。

**外部OpenAI/DMX关闭、无供应商Key，USD/CNY预算均为0；DEMO和真实Agent均关闭。**
明确启用的 `LOCAL_ASR` 使用当前Mac已安装的中文资产，不下载、不云端回退。
DEMO解析仍可选择，但不能把它的文字当实际识别；保留路线没有使用DEMO解析。
`LOCAL_NO_FEE` 表示零供应商费用的持久处理记录，不是人民币、模拟费率或UNKNOWN账单。

使用合成账号 `demo-a`；密码只在此候选的
`.cache/verification/local-asr-delivery-2026-12-10/runtime/project/.env.app`
中，由操作者在本机编辑器私下读取 `OFFERFLOW_DEMO_PASSWORD`。
不要读取仓库根或旧实例的配置，不把密码贴入聊天、命令参数、录屏或Git。

| 只读入口 | 实际记录与边界 |
|---|---|
| [合成投递](http://127.0.0.1:4222/applications/9111670c-a0cf-45f1-b2d7-77285767254d) | 虚构岗位、JD、简历与已完成轮次，不是真实求职经历。 |
| [录音与解析](http://127.0.0.1:4222/applications/9111670c-a0cf-45f1-b2d7-77285767254d/interviews/2d393ebf-4bbd-4ff9-92d9-a3822ca53b92/materials) | 展开“查看解析记录”，选择“本机中文语音识别”只看已有结果；不要再次点击“开始本机识别”。 |
| [原样证据](http://127.0.0.1:4222/applications/9111670c-a0cf-45f1-b2d7-77285767254d/interviews/2d393ebf-4bbd-4ff9-92d9-a3822ca53b92/evidence?asset=e5918a08-f777-4a87-9d2a-8b10cbee6e86) | 已正常采用的版本1，修订ID `8cbc90d6-d861-474c-a88f-c5008045c423`；本机识别来源、误字保留、时间未人工核对，不承诺可信跳转。 |

音频为§62同一份合成WAV，317284帧/16kHz即19.83025秒，
媒体时长向上取整为19831ms。这里是该样本的**第二次产品运行，不是第二个独立场景**：
本实例实际识别一次、一个82字符片段、一次 `LOCAL_NO_FEE` 记录。
“数据库连接时”等误字与异常标点未修正，脚本没有提供给识别器。
解析ID `fb44881c-c473-4071-abf8-fcbcff79a710` 在刷新及一次同卷停启后保持，
没有重识别、额外调用或新证据版本。此验证不是ASR语义质量或真实Agent验收。

页面已在1280/390宽实际查看。讲解时只读，不再上传、解析、采用、纠错、删除或提交；
本实例没有Agent报告、计划草稿、正式任务、日程、确认或提交。
需要可变交互时使用免登录 `/demo`，它只改变当前页面内存。

### 4222候选的检查、停止与恢复

本机私有目录 `.cache/verification/local-asr-delivery-2026-12-10/` **不是脱敏发布包**，
不随Git分发。新实例拥有MySQL33091、Rabbit56791、S3 9021，
workspace为 `b22bb70dcc89`。当前API/前端与独立Worker由正规detached入口保留。
已有Node24、JDK25、Docker及已安装语音资产是前置条件，不自动安装或拉取。

从仓库根先检查，不要重复启动：

```bash
node .cache/verification/local-asr-delivery-2026-12-10/runtime.mjs status
```

`ready=true` 要求五个匹配的进程、三个原容器/卷、API/代理健康与私有S3响应，
并核对native可执行物、外部provider关闭、零预算与Agent关闭。
`current.json`指向本次启动的进程指纹。只在需要停止此候选时执行：

```bash
node .cache/verification/local-asr-delivery-2026-12-10/runtime.mjs stop
```

已实际执行上述停止与同卷恢复，数据、配置、原容器ID和卷创建身份保留。
缺文件、包摘要或归属不符时停止核查，不删除卷、修改指纹、初始化、补种或下载。
部分服务仍运行时先诊断；以下只用于已核对原资源齐全的完整停止状态。
在两个独立终端中，各自从仓库根设置：

```bash
RUN="$PWD/.cache/verification/local-asr-delivery-2026-12-10"
DEMO="$RUN/runtime/project"
NODE="$(node -p 'process.execPath')"
export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25)}"
export PATH="$(dirname "$NODE"):/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
umask 077
```

终端A沿既有脚本恢复原依赖与API/前端，固定镜像 `--pull never`，失败即停止：

```bash
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/jobs.mjs" broker &&
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/assets.mjs" storage &&
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/local.mjs" start
```

API/代理就绪后，终端B启动独立Worker并追加日志：

```bash
set -o pipefail
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/jobs.mjs" worker 2>&1 | tee -a "$RUN/worker.log"
```

看到本次 `job_runtime_ready` 后，在另一终端从仓库根捕获新身份并检查：

```bash
node .cache/verification/local-asr-delivery-2026-12-10/runtime.mjs capture
node .cache/verification/local-asr-delivery-2026-12-10/runtime.mjs status
```

保持正常用户HOME以使用已安装语音资产；不要改为一个空HOME或触发资产安装。
手动运行要保留两个终端，没有开机自启/自动重启承诺；API重启后重新登录。
回退只是访问仍保留的 [4220](http://127.0.0.1:4220/) 或 [4218](http://localhost:4218/)，
不是迁移、覆盖或重建它们的数据。旧候选只能用各自下面的控制入口。

## 保留的4220候选（2026-12-10）

[首页](http://127.0.0.1:4220/) · [免登录样例](http://127.0.0.1:4220/demo) · [登录](http://127.0.0.1:4220/login)。
新实例为`4220/8090`，没有替换旧`4218/8088`、旧数据或六个共享容器。
用户已选择合成数据与本机展示；这里不提供公网地址、不要求真人材料。

API/独立Worker来自冻结代码`55a201b67ae595f4ac9312c26959fda85e61cb83`，
JAR摘要`dbcff3a5ffb44c96c3f49d47fc99545b5a5e000b45589af2a45e0cd7cfe5e5f2`；
前端树未变，逐字复用原已验证的35dist。
本轮3个定向单元、3个HTTP/MySQL/回环实例及实际页面观察见[task §59](../task.md#59-证据id合同与最新本机展示2026-12-10-utc)，
不把旧60项验收改称在该新源重跑。

**外部OpenAI/DMX关闭、无真实Key、人民币预算0。** 登录后的解析/复盘采用本地确定性DEMO，
`DEMO_CREDIT`不是实付费用。之前一次真实供应商复测因ID误用失败且已关闭；
下面的新模拟报告不是该失败被改写成成功，也不代表模型质量通过。

使用合成账号`demo-a`；密码只在此候选的
`.cache/verification/local-delivery-2026-12-10/build-v1/project/.env.app`
中，由操作者在本机编辑器私下读取`OFFERFLOW_DEMO_PASSWORD`并输入。
不要读取仓库根或旧实例的私有配置，不把密码贴入聊天、命令参数或录屏。

| 只读讲解入口 | 记录与边界 |
|---|---|
| [合成投递](http://127.0.0.1:4220/applications/b62da225-cf87-4a21-96c1-faf2bff13bc2) | 虚构缓存实验室、岗位/JD/简历与已完成讨论轮次，不是真实求职经历。 |
| [素材与证据](http://127.0.0.1:4220/applications/b62da225-cf87-4a21-96c1-faf2bff13bc2/interviews/5ab8edce-3df0-4f6e-be3b-f98008fbfc01/materials) | PNG经过真实本地核验；文字经DEMO解析/人工修订建立，不是OCR或录音。 |
| [模拟报告](http://127.0.0.1:4220/applications/b62da225-cf87-4a21-96c1-faf2bff13bc2/interviews/5ab8edce-3df0-4f6e-be3b-f98008fbfc01/analyses/7a94f59e-6fc4-4b1d-b852-ee190b6055a0) | 7次确定性Java模型动作、6次只读工具；引用来自实际选定证据版本，不评定真实表现。 |
| [未提交草稿](http://127.0.0.1:4220/applications/b62da225-cf87-4a21-96c1-faf2bff13bc2/interviews/5ab8edce-3df0-4f6e-be3b-f98008fbfc01/analyses/7a94f59e-6fc4-4b1d-b852-ee190b6055a0/plans/b2805df1-9662-4007-8956-643728e4e18d) | 只看，不勾双确认、不提交。当前没有正式任务、日程、通知、确认或提交记录。 |
| [日历](http://127.0.0.1:4220/calendar) | Asia/Shanghai准备窗口是合成时间约束，不是正式预约；过期后如实显示，不为讲解重种或改期。 |

实际Chrome已查看7页的1280/390布局；刷新和一次受控停机/恢复后，
同一报告、动作和草稿仍可读取，没有新run。需要可变交互时使用免登录`/demo`，
不要通过重新解析/复盘、保存修订、确认/提交或删除来改变上述保留路线。

### 4220候选的检查、停止与恢复

这些入口只操作本机保留目录，不随Git分发。新实例拥有独立MySQL33089、
Rabbit56789、S3 9019以及workspace `845f919c5435`；不使用旧实例的控制助手。
API/前端和Worker现以两个正规detached入口保留，**先检查，不要重复启动**：

```bash
node .cache/verification/local-delivery-2026-12-10/runtime.mjs status
```

`ready=true`同时要求匹配的5个进程、3个容器/卷、API/代理健康与私有S3响应，
并检查外部provider仍关闭、无Key配置且人民币预算0。
`current.json`指向最新进程指纹，不按进程名猜PID。需要停止时：

```bash
node .cache/verification/local-delivery-2026-12-10/runtime.mjs stop
```

本轮已实际验证该stop分支，再启动相同容器、卷和配置；数据没有重建。
文件/产物/归属不符时拒绝操作，不要编辑指纹、删除卷、运行初始化或下载补齐。
部分服务仍运行时先诊断；完整停止后的恢复在两个独立终端进行，
各自从仓库根设置：

```bash
RUN="$PWD/.cache/verification/local-delivery-2026-12-10"
DEMO="$RUN/build-v1/project"
NODE="$(node -p 'process.execPath')"
export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 25)}"
export PATH="$(dirname "$NODE"):/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
umask 077
```

终端A沿既有脚本恢复依赖和API/前端，固定镜像`--pull never`，失败即停止：

```bash
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/jobs.mjs" broker &&
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/assets.mjs" storage &&
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/local.mjs" start
```

API/代理就绪后，终端B启动独立Worker并追加日志：

```bash
set -o pipefail
env -i HOME="$HOME" PATH="$PATH" JAVA_HOME="$JAVA_HOME" "$NODE" "$DEMO/scripts/jobs.mjs" worker 2>&1 | tee -a "$RUN/worker.log"
```

出现本次`job_runtime_ready`后，在另一终端从仓库根捕获新身份并检查：

```bash
node .cache/verification/local-delivery-2026-12-10/runtime.mjs capture
node .cache/verification/local-delivery-2026-12-10/runtime.mjs status
```

手动运行要保留两个终端；没有自动重启/开机自启承诺，API重启后需要重新登录。
回退只是访问仍保留的[旧4218入口](http://localhost:4218/)，不是把新库覆盖到旧库；
若旧服务已停，使用下面的旧候选说明检查其原身份，不自动重建。

## 旧4218候选与历史记录

旧入口：[首页](http://localhost:4218/) · [免登录样例](http://localhost:4218/demo) · [登录](http://localhost:4218/login)。2026-12-06 的恢复与指南已获直接交接复核；2026-12-07 UTC 再次恢复同一候选，原记录、包与数据卷保留，页面及 API/代理重新可用。前端仍来自 `25d90c0`，API/Worker 仍来自 `1c50210`。以下保留旧候选的合成业务与启停记录，不是新4220实例的控制入口。

### 旧候选的三种能力

| 模式 | 可以展示什么 | 不能代表什么 |
|---|---|---|
| 免登录 `/demo` | 当前页面内存中的看板、预生成建议、两步确认与临时任务；刷新或重新进入后重置 | 不保存到账号，不上传、不调用模型；固定日程不是今天的真实日历 |
| 登录后的持久 DEMO | 真实 API、独立 Worker、数据库、队列与私有存储承载的原记录；刷新、重启后可读取 | 解析与复盘仍是确定性模拟；`DEMO_CREDIT` 不是人民币账单 |
| 尚未启用的真实 AI | 可以讲解受控供应商接线、人工确认与费用门禁 | DMX/OpenAI 均关闭；真实 ASR/OCR/模型质量、完整评测和公网交付尚未完成 |

### 沿旧记录只读讲解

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

### 旧候选的启动、状态与停止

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
| 用量和未知费用 | [UsageBudgetService](../server/src/main/java/dev/offerflow/parsing/UsageBudgetService.java) 区分预留、结算和未知用量；未知不记零，估算不当账单。本机演示关闭外部调用，历史收费批次单独留证。 |
| 删除与受管恢复 | [AgentCleanup](../server/src/main/java/dev/offerflow/agents/AgentCleanup.java) 使来源失效并清理派生内容；[RecoveryReplay](../server/src/main/java/dev/offerflow/recovery/RecoveryReplay.java) 在受管恢复中重放删除，未完成时不开放恢复门禁。本候选是未受管合成开发库，本轮只恢复进程，没有重做该恢复实验，也不承诺删除供应商副本。 |

更完整的机制与既有验证直接参阅 [design.md](../design.md)、[task.md](../task.md) §43–44、47及最新§58–59；不重复造一套需求或性能报告。旧复测失败、AUTH限制与未执行的32/40质量范围保留；源码同步不等于公网部署，当前交付只面向本机合成演示。
