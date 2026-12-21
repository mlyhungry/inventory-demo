# 第 11 步本地交接与独立复现

本说明对应公共制品 `0.2.0-rc.2`、独立 `inventory-demo` 与 Mango 候选包。本步验证同一公共核心在两个项目内可运行；真实模型中文验收已由用户明确跳过。以下操作只适用于隔离开发环境，不触碰生产数据库或业务身份。测试使用合成数据，凭据写入被忽略的 `.local/`，不粘贴到报告或提交。

## 交付件与边界

| 交付件 | 位置和用途 |
|---|---|
| 公共库 | 工作区 `../agent-local-release/agent-0.2.0-rc.2.zip`。解压后有 `com/` 文件仓库、`settings.xml`、`consumer/` 最小消费者、`接入指南.md` 和 `examples/read-only-query/` |
| 库存项目 | 本独立 Git 仓库；只声明 `agent-core` 与可选 `agent-responses` 的 GAV，不引用 Fruits reactor 或 Mango 类 |
| Mango 回归包 | `../agent-local-release/apps/`；仅用于隔离回归与回退演练，不是库存依赖 |
| 验收记录 | [11F 本地验证记录](11F-local-validation.md)，含已执行结果、失败边界与未验证项 |

JDK 21、Maven 3.9、MySQL 8、Redis 7。公共核心负责模型循环、工具准入、预算、模型输入投影、精确引用作用域、续问与操作状态判定；可选 Responses 包负责协议转换。库存项目负责 JWT、本人和仓库授权、固定 SQL、会话与 Redis/MySQL 端口实现、补货事务、持久回执及配置。Mango 的个人待办、财务、数据库迁移均不进入库存或核心。库存 POM 中不得出现 Fruits 源码路径、`systemPath`、`install-file` 或 Mango 依赖。

## 1. 在新目录核对并消费公共制品

把 ZIP 与库存仓库复制到一处**没有生产者源码**的新工作目录。不要复用开发机的 `~/.m2`；以下示例使用包内独立缓存。PowerShell 从该目录执行：

```powershell
Expand-Archive -LiteralPath ./agent-0.2.0-rc.2.zip -DestinationPath ./agent-0.2.0-rc.2
$bundle = (Resolve-Path ./agent-0.2.0-rc.2).Path
$env:AGENT_LOCAL_REPO_URI = ([Uri]::new($bundle.TrimEnd('\') + '\')).AbsoluteUri
Get-FileHash -Algorithm SHA256 ./agent-0.2.0-rc.2.zip
mvn -s (Join-Path $bundle 'settings.xml') "-Dmaven.repo.local=$bundle/.consumer-m2" -f (Join-Path $bundle 'consumer/pom.xml') clean verify
```

当前 ZIP SHA-256 为 `1B5AFE5EEFFCEE54BFA5B0BAFC089C1CEB357B541CA2CC4EAFE92EAADCEC1356`。该打包加入第三方接入指南和只读示例，Maven 仓库文件的摘要与 11F 验收时一致。最小消费者应为 **1 项通过、0 失败/跳过**。检查 `$bundle/.consumer-m2/com/mm/fruits` 下两份 JAR/POM 的 SHA-256 与包内 `README.md` 一致，两个 `_remote.repositories` 均写 `agent-local-release`。若仅靠旧缓存能成功、缺件时仍通过、或解析来源不是该文件仓库，B1 不通过。公开 Maven 插件和第三方依赖可来自正常镜像，公共 GAV 必须来自此包。

版本清单：`agent-core:0.2.0-rc.2` JAR `5BCF9C37761F75FE60442290B938BF24533A9689AF88319713F75CD6EB623630`，`agent-responses:0.2.0-rc.2` JAR `E8808BA0AD059E3CD3E72D32346C65E4464DC416D4AF604C53D5D968CCCA27E5`。POM 摘要、冻结源码提交与构建边界见包内 `README.md`。库存兼容表：Java 21 + MySQL 8 + Redis 7 + 库存迁移 V1–V3.3；Mango 候选 `1350134` 仍用 V19，旧 `86f68c1` 留作原回退演练基线；提取前 Mango 可读旧 v2 引用，直接读候选 v4 引用会返回 602，调用方应重新查询，不能把它当成成功结果。

## 2. 准备隔离库存库与缓存

建议新环境使用独立 MySQL、Redis 实例。端口 `33308`、`36381` 仅作例子；先确认没有同名容器或端口占用，若已有资源，改用自己的名称和端口。随机测试口令存于本地文件，文件不提交。以下命令在库存仓库根目录运行，`docker run` 不带 `--rm`，避免停机时自动删除夹具库：

```powershell
New-Item -ItemType Directory -Force .local | Out-Null
function New-TestSecret { [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)) }
$dbRoot = New-TestSecret; $dbUser = New-TestSecret; $redis = New-TestSecret
@("MYSQL_ROOT_PASSWORD=$dbRoot", 'MYSQL_DATABASE=inv_agent_it', 'MYSQL_USER=inventory_it', "MYSQL_PASSWORD=$dbUser") |
  Set-Content .local/mysql.env
@("REDIS_PASSWORD=$redis") | Set-Content .local/redis.env
docker volume create inventory-agent-handoff-mysql
docker volume create inventory-agent-handoff-redis
docker run -d --name inventory-agent-handoff-mysql --env-file .local/mysql.env `
  -p 127.0.0.1:33308:3306 -v inventory-agent-handoff-mysql:/var/lib/mysql mysql:8.0
docker run -d --name inventory-agent-handoff-redis --env-file .local/redis.env `
  -p 127.0.0.1:36381:6379 -v inventory-agent-handoff-redis:/data `
  redis:7 sh -c 'exec redis-server --requirepass "$REDIS_PASSWORD"'
docker exec inventory-agent-handoff-mysql sh -c 'mysqladmin ping -h 127.0.0.1 -u inventory_it -p"$MYSQL_PASSWORD" --silent'
Test-NetConnection 127.0.0.1 -Port 36381
```

MySQL 初始化需要时间，重复检查直到 `mysqladmin` 返回 `mysqld is alive`，并确认 Redis 端口测试的 `TcpTestSucceeded=True` 才继续。`mysql.env` 与 `redis.env` 必须留在 `.local/`；若使用已有隔离实例，可跳过容器创建，按该实例设置同名测试变量。测试账号仅授予 `inv_agent_it`，不要连接 Mango 数据库。库存测试自行应用 Flyway V1–V3.3，并以随机 project 插入/删除合成夹具；首次运行的数据库账号须有该**隔离库**建表权限。测试不得指向共享或生产库。

## 3. 用本地制品运行库存主例

继续在库存仓库根目录运行。设置测试环境变量后执行全量 `clean verify`；不需要 Mango 源码、Mango 进程或真实模型。若本地 Maven 镜像是私有源，在 `settings.xml` 加本地仓库 profile 时保留原有镜像配置，但不得改变两份公共 GAV 的来源。

```powershell
$env:INV_IT_JDBC_URL = 'jdbc:mysql://127.0.0.1:33308/inv_agent_it'
$env:INV_IT_DB_USER = 'inventory_it'
$env:INV_IT_DB_PASSWORD = $dbUser
$env:INV_IT_REDIS_PORT = '36381'
$env:INV_IT_REDIS_PASSWORD = $redis
mvn -s (Join-Path $bundle 'settings.xml') "-Dmaven.repo.local=$PWD/.local/handoff-m2" clean verify
```

预期 **33 项，失败 0、错误 0、跳过 0**：28 项 H2 单测，5 项真实 MySQL/Redis 集成测试。`InventoryHttpMySqlIT` 真实 HTTP/JWT/Responses 模拟端点主例核对 M1=3 行、M2=2 行、M3=待确认预览、用户显式确认后的 17 件回执、模型 6 次调用、待确认前 0 待办；`ResponseDropRecoveryMySqlIT` 将确认已成功后的响应 3 次改为 502，按原 O 读取并重试，再重启应用后重复，最终 3 头 3 行、孤儿 0；`RestockOperationMySqlIT` 运行 20 并发，H2 测试在三处写入时点注入事务异常并核对回滚。上述模拟端点只验证协议与业务约束，不证明真实模型中文理解。

核对 `flyway_schema_history` 最新成功版本为 `3.3`，重复运行 `clean verify` 应不重复迁移。库存 `target/inventory-demo-0.1.0.jar` 解包后，`BOOT-INF/lib/` 中两份公共 JAR 各一份且摘要与上表一致。记录 JDK/Maven、Git 提交、ZIP 和四份制品 SHA、`_remote.repositories`、Flyway 版本、测试 XML 汇总和失败日志的脱敏摘要。不要复制 JWT、Redis/MySQL 口令、原始模型请求或完整引用令牌。

## 4. 双项目与回退证据

本地双应用证据见 [11F 记录](11F-local-validation.md)：相同用户 ID `42` 下，JWT 双向互换均 401；同 session UUID、消息号和操作 UUID 的历史、工具、授权、操作和回执留在各自项目；两套 MySQL/Redis 凭据交叉拒绝，两个模型端点和密钥不会串用；各停一端应用、MySQL/Redis 或模型端点，另一端主例仍运行。Mango `1350134` 干净检出完整回归 198 项（13 项既有条件跳过），Onion Edge 对该候选 20/20、提取前旧包 20/20；用户类型变化后旧 JWT 立即失效、新低权限令牌不能重放旧引用。提取前旧包与最终 `1350134` 候选的 V19 个人待办、回执双向切换和重复确认已实测。库存开关回退时，`INV_RESTOCK_ENABLED=false` 阻止新预览与未提交确认、保留 GET/取消和已成功回执；`INV_AGENT_ENABLED=false` 停止新聊天。Mango 回退到旧包时保留 V19 和成功回执，让带 v4 引用的客户端重新查询。

新环境若只运行第 1–3 节，证明**单独接入和库存主例可复现**；不能因此声称同 ID 双项目、Mango 回退、Onion 页面在新环境也通过。双端复验须额外使用 `apps/` 下经摘要核对的 Mango 包、独立 Mango MySQL/Redis 与测试身份，按 11F 记录逐项执行。不要为了复现库存而接入 Mango 数据源或复制 Mango 身份密钥。

## 复用成本与继续抽取的判断

以当前 Git 工作树的 `src/main/java` 非空行数计，不含测试、SQL、POM、生成代码；这不是工时或节省比例。生产类按**主要职责**各归一类，跨职责类不会重复计数：

| 归类 | 当前规模 | 主要内容与结论 |
|---|---:|---|
| 公共制品 A | `agent-core` 33 个 Java 文件、1035 非空行；`agent-responses` 1 个文件、94 非空行 | 相对提取前 `c9c921f`，核心新增 8 个文件、修改 2 个，协议新增 1 个；Mango 宿主 6 个生产文件改用共享规则。A 是一次性公共提取，不可算作库存节省代码量 |
| 库存业务 B | 8 个文件、661 非空行 | 仓库授权、库存字典、固定 SQL、快照重算、补货操作事务及业务 HTTP 映射；不能抽成无业务依赖核心 |
| 库存宿主 C | 7 个文件、680 非空行 | JWT 鉴权、Spring 装配、会话/聊天 HTTP、模型配置、Redis 编解码、会话 MySQL 持久化与租约；会话数据库结构及事务在本项目 |
| 可疑重复 D | 未发现另写一套模型循环、Responses 编解码、引用令牌作用域或操作状态机 | 两端 Redis JSON 端口、会话 CRUD 和错误映射仍分别装配；现在的业务字段、缓存前缀和数据库表不同。先保留在宿主，第三个消费者出现同样编码或租约逻辑时，再按实际重复行和故障率评估可选 Redis/存储适配包 |

上述 A 的文件变动由 `git diff --name-status c9c921f 00d44e7 -- agent-core/src/main/java agent-responses/src/main/java mango-backend/src/main/java/com/mm/fruits/mango/agent` 得出；B/C 合计覆盖库存 15 个生产 Java 文件，按非空行统计共 1341 行。库存 `InventorySecurityConfig` 归 C（JWT 鉴权），其余 8 个 query、warehouse-scope 与 operation 类归 B；6 个应用/会话/模型配置类归 C。Mango 修改的原始差异为新增 171 行、删除 140 行，核心新增 478、删除 3 行，Responses 新增 106 行；这些是 Git 差异行（含空行），不可与当前非空行相加。库存另有 7 个 SQL 迁移文件、117 非空行，独立计数。库存 `application.yml` 用 14 个 `INV_*` 外部变量、1 个静态 project-id 绑定；测试另有 5 个 `INV_IT_*` 连接变量。**实际人工工时未记录**，不能从提交时间可靠推断，本次成本表将其列为未采集项，不编造节约百分比。

五个共用生产调用点：Mango `AgentChatService`/库存 `InventoryChatService` 使用 `AgentEngine`；Mango `QueryDataAgentTool`/库存 `StockSnapshotQueryService` 使用 `AgentQueryEngine` 与精确引用；Mango `AgentSessionContextStore`/库存 `InventoryResultSessionService` 使用 `AgentContinuationPolicy`；Mango `AgentActionService`/库存 `RestockOperationService` 使用 `AgentOperationPolicy`；Mango `OpenAiResponsesAgentProvider`/库存 `InventoryModelConfig` 使用 `ResponsesProtocolAdapter`。详细正反用例及测试结果见 11F 记录。两宿主仍各自实现业务权限、锁、事务和回执持久化，不能把这些说成公共库现有能力。

## 判定与待办

本地已验证：冻结公共实现可被最小消费者和独立库存项目从本地文件仓库消费，库存真实 MySQL/Redis 主链、确认丢响应恢复、Redis 不可达时旧引用拒绝和成功回执读取、运行中 Redis 短暂重启后的续问与确认、写头后首条明细前强制杀进程的回滚与同 O 恢复均通过，Mango 既有功能及隔离回退有测试证据。**第三人在另一台机器照本说明复跑尚未发生**，该项记未验证；当前 ZIP 在本机新缓存通过 B1，库存项目在本机隔离库通过 33/33。用户明确跳过真实模型三组，记“跳过、未验证”，不能归入 33 项或宣布真实模型通过。内部 Maven 仓库不在本步交付范围，本地 ZIP 是交付形式。首条明细后、回执更新前分别通过同步异常测试证明回滚，未以操作系统杀进程重做这两个时点；不能用单点进程演练替代所有中断情形。

错误或疑似重复写入时，先停库存新确认入口，按原 O 查询 `inv_operation`、`inv_todo`、`inv_todo_line` 并对账；不可换消息号试探。保留脱敏证据后修复，再跑受影响分支与 Mango 回归。演练结束后先保存测试 XML、迁移版本和操作计数，再核对资源名称，只清理**本说明创建的**两个容器与卷：

```powershell
docker inspect inventory-agent-handoff-mysql inventory-agent-handoff-redis --format '{{.Name}} {{.Mounts}}'
docker rm -f inventory-agent-handoff-redis inventory-agent-handoff-mysql
docker volume rm inventory-agent-handoff-redis inventory-agent-handoff-mysql
```

不得清理其他项目资源。第 12 步再处理正式发版、全系统迁移、生产配置、灰度监控和生产回退。
