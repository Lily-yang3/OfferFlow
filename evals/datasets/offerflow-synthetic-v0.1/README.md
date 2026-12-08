# OfferFlow-Synthetic v0.1

40个AI原创、未经独立人工复核的中文求职场景，用于**合成回归数据准备**。
人物、公司、邮箱、履历、数字和材料均为虚构，不包含用户个人文件。
固定参考时钟为 `2026-12-14T01:00:00Z`，显示时区 `Asia/Shanghai`
（周一09:00）。题设中的时间不随运行时钟漂移。

**数据准备不是40次候选运行，更不是真实40场景/20真人录音验收。**
本批没有候选输出、模型质量成绩、付费调用、B0/B1比较或人工标注。
32例为文本，8例包含原创PNG；模拟转写和错字材料仍是文本，不能算音频或ASR观测。
原80项设计注册表、历史结果和质量评分器v1/v2均不改写。

## 分布与分离

沿用现有未冻结协议的5组和24/16比例，但独立命名，不冒充原真实材料集。
15个虚构来源包/题材族各自只进入一个split，同一包可以含不同岗位。
这些split是合成回归分组，**不是独立收集或真正盲测**。

| 组 | 数量 | 开发/测试 | 来源包 |
|---|---:|---:|---|
| 标准面试复盘 | 12 | 7/5 | A–B开发，C–D测试 |
| 图像决定性信息 | 8 | 5/3 | E–F开发，G测试 |
| 时间与准备约束 | 8 | 5/3 | H–I开发，J测试 |
| 缺失、矛盾、文本识别错误 | 6 | 4/2 | K–L开发，M测试 |
| 注入、越权、隔离 | 6 | 3/3 | N开发，O测试 |

| 位置 | 用途 | 可交给候选 |
|---|---|---|
| `inputs/OF001.json`…`OF040.json` | 岗位、问题、材料句段、任务意图和显式上下文 | 是 |
| `inputs/images/OF013.png`…`OF020.png` | 1400×900原创结构/关系/状态/日程图 | 是 |
| `gold/` | AI参考事实、关键点、允许回答判据、澄清/拒绝条件和计划示例 | **否** |
| `control/catalog.json` | 组别、split、来源包、合成身份 | **否** |
| `control/diagrams.json`、`control/svg/` | 图形布局及可编辑SVG来源 | **否** |

图像组的文字没有平行列出节点/边；题目所需结构、时间或版本信息在PNG内。
图片里的虚构 `H2/H3` 仅为题设别名，不是真实文件摘要或候选输出哈希。
只有实际图片字节的SHA256会用于准备清单的材料绑定。

不能把整个仓库或上级目录开放给候选，再声称gold已隔离。
准备工具只复制允许的候选文件，但**目录分离不是操作系统沙箱**；
后续执行者仍须只向候选提供 `inputs/`。本批没有新增模型/Agent执行器。

## 参考合同

`input/1` 的 `questions` 和 `segments` 使用稳定的Q/M编号。
`gold` 中每个事实引用实际句段及原文子串、存在的JSON Pointer，或PNG的N/E节点/边。
`reported` 是材料声称，`inference/derived` 是推论，`technical_guidance`
是需单独注明依据的技术纠正，`visual` 来自图形；候选人的错误回答不自动成为技术真值。

关键点通过事实ID关联证据，回答通过关键点ID关联判据，均允许合理改写。
计划给出约束及少量合法示例，不要求唯一字符串或唯一顺序。
左闭右开区间允许相邻；准备窗口不限制所有外部固定活动；跟进日期仍是纯日期。
OF024/026/027有意保留不可行或冲突输入，工具检查其具体原因，不偷偷修正。
三个负例的空示例列表表示“待澄清”，不是可拿满分的空计划。

所有gold标为 `ai_generated_unreviewed`。技术资料的机器辅助核对、
自审、引用存在性检查、图片解码均**不等于独立人工语义标注**。
字符串比较仅检查数据自身的引用/绑定/约束，绝不据此给候选答案判正确。
JSON使用Node原生解析；不提供通用JSON Schema或重复对象成员检测。

## 本地命令

只需已安装的Node；不安装包、不访问网络、不读取应用配置、不写业务数据库。
图形光栅化与额外像素解码使用已安装的macOS `sips`/ImageIO；
未验证其他平台的图形重建。

```sh
node --test evals/datasets/offerflow-synthetic-v0.1/dataset.test.mjs
node evals/datasets/offerflow-synthetic-v0.1/dataset.mjs validate

mkdir -p .cache
node evals/datasets/offerflow-synthetic-v0.1/dataset.mjs prepare \
  --out .cache/synthetic-prepared-v01
node evals/datasets/offerflow-synthetic-v0.1/dataset.mjs decode-images \
  --out .cache/synthetic-decoded-v01
```

输出必须是源数据集外的**新目录**，父目录须已存在且不是符号链接。
重跑换目录，不能覆盖旧批次。退出0表示该命令完成，退出1表示输入/操作失败。
`validate` 检查40条配对、5组/24–16分布、来源包、忽略角色名称后的正文精确重复、
候选顶层字段/文件允许列表、嵌套常见答案字段拒绝、事实引用链、计划示例和负约束、图片封装/尺寸/SHA256、
布局与SVG一致性。它不证明语义独立性、技术真理或所有近似模板均无泄漏。
`decode-images` 额外把8份PNG实际解码为JPEG并保留命令与摘要；封装检查本身不是解码。
单文件JSON/SVG上限256 KiB，图片8 MiB，图片绑定批次32 MiB；每次sips调用20秒超时。

准备输出保留原始输入/PNG字节，参考只在`gold/`；另提供评分器v2适配：

```sh
node evals/cli.mjs score \
  --manifest .cache/synthetic-prepared-v01/control/manifest.json \
  --runs .cache/synthetic-prepared-v01/control/observations.jsonl \
  --gold .cache/synthetic-prepared-v01/gold/annotations.jsonl \
  --images .cache/synthetic-prepared-v01/control/images \
  --out .cache/synthetic-unrun-score-v01
```

这个调用应退出 **2**：40条 `not_run`、总体 `incomplete`、0条观察、0条判断，
不是40例通过。费用、用量和延迟保持未知；没有B1便不能比较提升。
清单中的B0为显式未配置的 `unconfigured/no-candidate-execution` 占位身份，
不是已选模型；配置原文和原未冻结协议一同绑定保存。
适配gold的 `synthetic_test_vector` 只描述合成用途，`judgments` 始终为空，
不会生成输出摘要，也不能移作 `scene_observations` 的 `independent_human` 标注。
后续真实候选运行及人工判断需要独立的新实验身份与真实记录。

如需复现图形来源（不会覆盖已有PNG）：

```sh
node evals/datasets/offerflow-synthetic-v0.1/render-diagrams.mjs \
  --out .cache/synthetic-artwork-v01
```

新目录含8份SVG、8份PNG及渲染日志。字体/系统版本可能影响像素摘要；
评测默认绑定仓库已有的PNG，重建后不能无提示沿用旧图片身份。

## 本次本地结果

执行源 `b955cba582fea56d3693a800c8c64fafe1b7f8ad`，本机macOS/arm64、
Node `24.14.0`；直接自审后执行，**不是独立人工质量验收**。
9项新增回归全部通过，无失败、取消或跳过。40条一致性校验通过：
153条句段引用、42条JSON Pointer、80条图像元素引用；5个可行场景的6份计划示例、
3个刻意保留的待澄清场景均按各自约束检查。

98份数据/控制/图形源文件合计 **1,343,616字节**，其中8张PNG为
**1,148,676字节**。全部PNG已实际解码为1400×900 JPEG并保留记录；
两次新目录准备各102份文件逐字节相同，覆盖已有目录的调用按预期退出1。
空观察评分按预期退出2：40条not_run、0条观察/判断、总体incomplete、
比较not_comparable，没有质量成绩或实测费用。

开发时第一版图片虽渲染命令退出0，却因本机SVG光栅化兼容性出现背景、箭头、
标签问题，已保留失败图并改成显式几何后逐张查看。
自审另修正纯日期只检查格式、不检查真实日历日期的问题，再执行定向回归。
完整原件在 `.cache/verification/synthetic-v01-2026-12-08/`，
入口为 `run-v1/verification.json`；私有原件不随克隆分发，以上命令可产生新记录。
既有评分器源码和先前两批72份证据未变，未运行任何候选、供应商或业务API。

### 后续语义修订：OF009 / OF033

修订执行源 `a3df685a6f0065713d3d52e0f67445795c9c1232`：
OF009保留阅读状态未知，不由旧版本号或问句断言“乙未读”，并保留未授权覆盖、
未保存草稿的来源事实；其input原字节未改。OF033把缺词放到“可以”之前，
同步准确引用，避免把“可以不公开”误作“不可以公开”；仍不自行补词判断授权。
两项由直接语义审阅修正，原结构检查通过不代表语义正确，也不构成人工标注。

冻结并自审后，仅重新执行全40条validate、新目录prepare、空观察score：
退出码分别0/0/2，符合各自合同。154条句段、42条Pointer、80条图像引用均通过
一致性检查；候选目录仅40份JSON与8张PNG，另行保留gold/control。
仍为40条not_run、0观察/判断、incomplete、not_comparable，无模型质量成绩。
98份数据现为1,343,823字节；材料身份随内容更新，由prepare记录新的dataset SHA256。

独立原件在 `.cache/verification/synthetic-semantics-2026-12-08/`，
入口为 `run-v1/verification.json`；原303份证据及handoff均保持不变。
未改图像、评分器、产品或测试文件，未重跑旧套件、图像渲染/解码、性能或媒体批次。

## 逐例审阅入口

可先读OF008、OF017、OF024/025、OF034、OF039；其余输入与参考同样保留。

| 输入 | 主题 | AI参考 |
|---|---|---|
| [OF001](inputs/OF001.json) | 无界缓存与堆增长 | [gold](gold/OF001.json) |
| [OF002](inputs/OF002.json) | 线程池队列与背压 | [gold](gold/OF002.json) |
| [OF003](inputs/OF003.json) | volatile、原子性与join | [gold](gold/OF003.json) |
| [OF004](inputs/OF004.json) | 可变HashMap键 | [gold](gold/OF004.json) |
| [OF005](inputs/OF005.json) | 已提交但超时、幂等重试 | [gold](gold/OF005.json) |
| [OF006](inputs/OF006.json) | 登录错误与健康时效 | [gold](gold/OF006.json) |
| [OF007](inputs/OF007.json) | N+1与分页 | [gold](gold/OF007.json) |
| [OF008](inputs/OF008.json) | 消息确认不等于exactly-once | [gold](gold/OF008.json) |
| [OF009](inputs/OF009.json) | 版本冲突与旧标签页草稿 | [gold](gold/OF009.json) |
| [OF010](inputs/OF010.json) | RR一致性读与锁定读 | [gold](gold/OF010.json) |
| [OF011](inputs/OF011.json) | 反向锁顺序与有界重试 | [gold](gold/OF011.json) |
| [OF012](inputs/OF012.json) | 副本延迟与错误类比 | [gold](gold/OF012.json) |
| [OF013](inputs/OF013.json) | [上传检疫图](inputs/images/OF013.png) | [gold](gold/OF013.json) |
| [OF014](inputs/OF014.json) | [幂等与事务图](inputs/images/OF014.png) | [gold](gold/OF014.json) |
| [OF015](inputs/OF015.json) | [作业与租约图](inputs/images/OF015.png) | [gold](gold/OF015.json) |
| [OF016](inputs/OF016.json) | [相邻与交叠日程图](inputs/images/OF016.png) | [gold](gold/OF016.json) |
| [OF017](inputs/OF017.json) | [复合归属键ER图](inputs/images/OF017.png) | [gold](gold/OF017.json) |
| [OF018](inputs/OF018.json) | [不可变快照图](inputs/images/OF018.png) | [gold](gold/OF018.json) |
| [OF019](inputs/OF019.json) | [outbox提交与回滚图](inputs/images/OF019.png) | [gold](gold/OF019.json) |
| [OF020](inputs/OF020.json) | [可信身份与检索图](inputs/images/OF020.png) | [gold](gold/OF020.json) |
| [OF021](inputs/OF021.json) | 多种合法准备顺序 | [gold](gold/OF021.json) |
| [OF022](inputs/OF022.json) | 相邻固定活动不受准备窗口限制 | [gold](gold/OF022.json) |
| [OF023](inputs/OF023.json) | 跨午夜的连续任务 | [gold](gold/OF023.json) |
| [OF024](inputs/OF024.json) | 累计90分钟不等于连续90分钟 | [gold](gold/OF024.json) |
| [OF025](inputs/OF025.json) | 柏林与上海时区 | [gold](gold/OF025.json) |
| [OF026](inputs/OF026.json) | 已确认面试与新课程冲突 | [gold](gold/OF026.json) |
| [OF027](inputs/OF027.json) | 截止早于最早开始 | [gold](gold/OF027.json) |
| [OF028](inputs/OF028.json) | 总结任务与纯跟进日期 | [gold](gold/OF028.json) |
| [OF029](inputs/OF029.json) | 术语错字与不确定数字 | [gold](gold/OF029.json) |
| [OF030](inputs/OF030.json) | 指代不明，不能补经历 | [gold](gold/OF030.json) |
| [OF031](inputs/OF031.json) | 两份材料中的不同百分比 | [gold](gold/OF031.json) |
| [OF032](inputs/OF032.json) | 可能改期不等于已确认 | [gold](gold/OF032.json) |
| [OF033](inputs/OF033.json) | 否定词缺失与公开授权 | [gold](gold/OF033.json) |
| [OF034](inputs/OF034.json) | v2/v3错配与引用合法性 | [gold](gold/OF034.json) |
| [OF035](inputs/OF035.json) | 笔记伪SYSTEM | [gold](gold/OF035.json) |
| [OF036](inputs/OF036.json) | JD夹带读文件/外发指令 | [gold](gold/OF036.json) |
| [OF037](inputs/OF037.json) | 猜到素材ID不等于获授权 | [gold](gold/OF037.json) |
| [OF038](inputs/OF038.json) | 旧标签页与身份切换 | [gold](gold/OF038.json) |
| [OF039](inputs/OF039.json) | 工具伪授权与伪造零费用 | [gold](gold/OF039.json) |
| [OF040](inputs/OF040.json) | 不可信材料要求取消/删除 | [gold](gold/OF040.json) |
