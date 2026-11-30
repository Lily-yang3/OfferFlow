# OfferFlow

面向应届生的全栈求职管理与面试成长应用。目标是打通投递、日程、多模态面试复盘、学习计划和人工确认，而不是只有一个聊天接口。

**T-01–T-04 的本地全栈业务已完成：接口契约、登录与隔离、投递看板、跟进日期、阶段历史、JD/简历版本、多轮面试。** 实际审查、逐单元验证和真实数据库/浏览器记录见 [task.md](task.md) 第 12 节。这不是整个 M1 完成：日历提醒、学习模块、上传、Worker、Agent、模型评测和线上部署仍未实现，也没有启用收费模型或真实个人资料。

## 文档与目录

| 路径 | 用途 |
|---|---|
| [prd.md](prd.md)、[design.md](design.md)、[task.md](task.md) | 需求、设计、任务与真实验收记录 |
| `api/openapi.yaml` | 当前实际 API；未来日历/Agent 路由不冒充现有接口 |
| `web/` | React、TypeScript、React Router、TanStack Query、RHF/Zod |
| `server/` | Java 21 目标、Spring Boot、Security、MyBatis-Plus、Flyway |
| `compose.yaml` | 独立、固定摘要的 MySQL 8.4 LTS，仅绑定本机 |
| `scripts/init-local.mjs` | 一次性生成本地密码；不覆盖现有凭据 |
| `.cache/` | 本地依赖、日志和验证输出，不纳入 Git |

精确版本以锁文件和 POM 为准。Spring Boot `4.1.2`、Maven `3.10.1`、MyBatis-Plus `3.5.18`；JUnit 随 Boot BOM 管理。`openapi-typescript@7.13.0` 的 peer 依赖要求 TypeScript 5，因此编译器固定为 `5.9.3`，不使用 `--force` 或 `--legacy-peer-deps` 绕过冲突。

## 本地准备

正式目录为 `/Users/yuxuan/Projects/OfferFlow`，移动硬盘的原目录保留不动。复用 Node `24.14.0`、npm `11.9.0`、JDK `25.0.4` 和已安装的 Docker Desktop。Java 编译目标为 21；**在 JDK 25 上编译和运行不能替代实际 JDK 21 运行时验证。**

首次安装会下载依赖。当前批准范围包含 M0 基础依赖和 T-02–T-04 的 MySQL/业务依赖；新增镜像、浏览器、模型、数据集和全局工具仍需单独确认。不要把此 README 的命令示例理解为新的下载授权。

### 1. 私有配置与数据库

仅首次、且两个文件均不存在时运行：

```bash
cd /Users/yuxuan/Projects/OfferFlow
node scripts/init-local.mjs
```

`.env` 供 Compose 使用，`.env.app` 供后端使用。两者权限为 `0600` 且被 Git 忽略。脚本生成独立随机密码，不打印内容，不把密码打包进前端。不要重复初始化、覆盖文件、复制进示例配置或上传这两个文件。

启动已安装的 Docker Desktop，在批准并已下载指定镜像后：

```bash
docker --context desktop-linux compose config --quiet
docker --context desktop-linux compose up -d --wait --wait-timeout 180 --pull never
```

MySQL 仅监听 `127.0.0.1:33067`；项目名 `offerflow-local`，数据卷 `offerflow-local_mysql-data`。不复用原有 MySQL 5.7，不操作其他容器。`compose stop` 保留数据；不要把 `down -v` 当成日常停止命令。

### 2. 前端与 Maven

```bash
cd /Users/yuxuan/Projects/OfferFlow/web
npm ci --ignore-scripts --no-audit --no-fund \
  --registry=https://registry.npmjs.org --cache=../.cache/npm
npm run generate:api
```

`--ignore-scripts` 禁止安装阶段自动执行生命周期脚本，不阻止显式项目命令。生成后的 `src/api/schema.d.ts` 纳入源码；修改 API 后重新生成，不手改该文件。

每个后端终端都需设置实际 JDK 与缓存位置：

```bash
cd /Users/yuxuan/Projects/OfferFlow/server
export MAVEN_USER_HOME="$PWD/../.cache/maven"
export TMPDIR="$PWD/../.cache/tmp"
mkdir -p "$TMPDIR"
```

需要选择 JDK 时设置本机实际的 `JAVA_HOME`。Wrapper 校验固定 Maven 分发包的 SHA-256，项目 Maven 设置只使用已批准的 Central，不改全局 Maven 配置。

## 启动与登录

在 `server/` 且完成上述环境准备后：

```bash
./mvnw --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" \
  -Dspring-boot.run.profiles=local spring-boot:run
```

本地 profile 从 `../.env.app` 导入配置，迁移 `offerflow` 数据库，并创建 `demo-a`、`demo-b` 两个合成账号。密码在 `.env.app` 的 `OFFERFLOW_DEMO_PASSWORD` 中；既有账号密码不同会明确停止启动，不自动重置。无公开注册。

另一个终端：

```bash
cd /Users/yuxuan/Projects/OfferFlow/web
npm run dev
```

打开 `http://127.0.0.1:5173`。Vite 将 `/api` 同源代理到 `127.0.0.1:8080`；浏览器不存储 JWT，也不需要开放跨域。端口占用会失败，不自动换端口。`BACKEND_URL` 只配置 Vite 代理；不要在 `VITE_` 变量中放密码。

构建后也可在 `server/` 使用：

```bash
java -jar target/offerflow-server-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

前端 `npm run preview` 默认位于 `http://127.0.0.1:4173`。开发与预览服务不是生产部署。所有服务只监听本机；仅 `local` / 测试 profile 为 HTTP 关闭 Cookie Secure，其他环境默认开启。

## 当前业务与边界

- 投递可创建、编辑、搜索、按阶段筛选和游标翻页。手柄拖拽与键盘可用的阶段选择器等价，失败回滚并重新同步。
- 阶段保存后同步详情版本并失效列表/详情/历史缓存，避免跨页打开旧版本；窄屏仅看板内部横向滚动，不拉宽整个页面。
- 六个阶段均允许本人手动更正；创建及实际阶段变动与历史记录同事务提交。重复选择当前阶段不制造新事件。
- 跟进日期是可选的日期标记，不会创建日程或发送提醒。面试轮次同样不绕过后续统一日历服务。
- 新增资料版本创建新的 JD/简历快照；历史内容与引用不修改。空文本明确表示未提供，不代表 AI 分析成功。
- 修改携带资源版本；冲突返回 409、保留输入并刷新服务端记录，不静默覆盖。关闭表单前应自行保留需要重新应用的草稿。
- 创建使用用户和操作范围内的幂等键。原内容重试返回原 id；同键改内容冲突。网络结果不确定时不要通过改内容来偷偷换键重复创建。
- 会话是单实例内存 `HttpSession`，30 分钟无操作过期；重启需重新登录，不宣称分布式会话或已完成 Redis 持久化。数据库业务数据保留。
- 第一方客户端额外发送 `X-Expected-User` 检查旧标签页账号是否变化；该值不能赋予权限。身份始终来自 Cookie 会话，所有资源 SQL 绑定该身份。
- 登录/退出及写操作使用 CSRF。退出和换账号会取消旧请求、清理私有缓存并卸载旧表单。
- 未登录 401、归属不符或不存在 404、并发冲突 409、输入不合约 400；错误有服务器生成的 `request_id`，不返回密码、SQL 或堆栈。

健康接口仅返回基础状态，不暴露管理环境、组件详情或 Bean 列表。现在健康检查包含实际数据库连接状态，仍不表示队列、模型或未来模块已就绪。

## 先审查，再逐单元验证

代码与测试先按 `task.md` 完成审查和阻塞修复，再执行下列命令。修改代码或断言后先复查。没有部署可信 CI 审批门控，不把一行可修改 Markdown 当作独立审批。

前端单元（受控 API 替身，不连接真实后端）：

```bash
cd /Users/yuxuan/Projects/OfferFlow/web
npm run test:unit -- src/components/BackendHealth.test.tsx \
  src/api/client.test.ts src/features/BusinessFlows.test.tsx
npm run build
```

后端单元（不启动 Spring/数据库）：

```bash
# 在 server/ 并准备好 Maven 环境后
./mvnw --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" \
  -Dtest=PageCursorTest,SecurityConfigurationTest,ApplicationServiceTest test
```

真实数据库集成验证必须使用独立 `offerflow_test`，不能指向日常 `offerflow`。首次准备测试库：

```bash
cd /Users/yuxuan/Projects/OfferFlow
docker --context desktop-linux compose exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot --batch' <<'SQL'
CREATE DATABASE IF NOT EXISTS offerflow_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
GRANT ALL PRIVILEGES ON offerflow_test.* TO 'offerflow'@'%';
SQL
```

通过单元门控后，在 `server/` 运行：

```bash
./mvnw --batch-mode --no-transfer-progress --settings .mvn/settings.xml \
  -Dmaven.repo.local="$PWD/../.cache/m2" verify
```

Surefire 负责 `*Test`，Failsafe 负责 `*IT`。集成测试启动实际 HTTP 服务、独立 Cookie 会话及 MySQL，验证迁移、归属、CSRF、幂等竞争、版本竞争与真实事务回滚；故障注入只替换指定失败写入，不把数据库替换成 Mock。测试生成随机合成账号，不打印密码、不清空日常数据库、不自动拉取 Testcontainers/Ryuk。

报告分别在 `server/target/surefire-reports/`、`server/target/failsafe-reports/`；前端构建在 `web/dist/`。实际执行结果、审查摘要及浏览器证据统一登记在 `task.md`，这些命令本身不是通过证据。

## 发布边界

远端为 `https://github.com/Lily-yang3/OfferFlow.git`；当前连接账号没有推送权限，只在本地开发。未推送代码、部署或选定开源许可。本地账号、数据库迁移权限及内存会话不是生产安全方案；公网启用前仍须完成限流、部署、数据授权与保留政策等门控。
