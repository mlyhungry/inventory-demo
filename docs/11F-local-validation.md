# 11F 库存本地验证记录（未达完整通过）

记录日期：2026-12-21。库存工程为独立 Git 仓库，未加入 Fruits reactor。使用 JDK 21、隔离 MySQL 8 与独立 Redis 7、本机 Responses 模拟端点、合成用户 42/43 和随机测试项目；未使用真实业务数据。库存、Mango 与 Onion 均未部署或推送。

## 冻结制品与构建

- 公共源码冻结提交：Fruits `00d44e7b70073fbdf73f34409c7254e2ed048915`；`git diff --exit-code 00d44e7 HEAD -- agent-core agent-responses` 为零差异。
- `agent-core:0.2.0-rc.2` JAR SHA-256：`5BCF9C37761F75FE60442290B938BF24533A9689AF88319713F75CD6EB623630`。
- `agent-responses:0.2.0-rc.2` JAR SHA-256：`E8808BA0AD059E3CD3E72D32346C65E4464DC416D4AF604C53D5D968CCCA27E5`。
- 库存以全新 `.local/final-m2` Maven 缓存和 Fruits 忽略目录下的只读候选文件仓库 settings 执行 `clean verify`，通过；最终 `target/inventory-demo-0.1.0.jar` 中每种 JAR 恰一份，摘要与上述值、独立缓存相同。11B4 的最小消费者双空缓存正例、三种缺件负例和 Mango 排除公共模块的 C 构建证据见 Fruits `zzDocs/业务Agent/10-11B4-rc2-制品重冻记录.md`。候选制品尚未发布到内部制品库。

## 本地测试结果

| 范围 | 已执行结果 | 边界 |
|---|---|---|
| 最终源码补充验证（2026-12-21） | 基于本地 ZIP 文件仓库和独立 Maven 缓存执行 `mvn clean verify`：35 项，30 通过、5 项因未提供专用 MySQL/Redis 环境按条件跳过，失败 0、错误 0。新增 Responses 401 与慢端点失败契约用例均通过；检查确认一次请求、不回显本地测试凭据。 | 这是无容器环境下的当前源码验证，不替代下方专用 MySQL/Redis 可用时的 33/33 历史全量结果。慢端点用例不承诺精确超时 SLA；本机 SDK 对 1 秒设置的观察结果存在约 1 秒断开或收到延迟响应后失败两种表现。真实模型仍未启用。 |
| 库存 `mvn clean verify` | 增加响应丢失恢复及两个事务故障时点用例后，在专用 MySQL 8、Redis 7 上重新执行：33 项（H2 28、MySQL/Redis 5），失败 0、错误 0、跳过 0；专用库存库已迁移到 V3.3，重复迁移无变化 | 真实模型未启用 |
| 三轮 HTTP 主例 | JWT → `/inventory/agent/chat` → Responses 本机模拟端点 → MySQL/Redis → 待确认预览 → 用户单独确认 → 原回执 GET；M1 三行，M2 两行且不含轮间新增行，M3 预览 2 行 17 件；6 次模型请求、3 次工具调用、待确认前 0 待办、确认后 1 待办 | 模拟端点按脚本选工具，不证明真实模型中文理解 |
| 出站与假成功 | 六次协议请求均为 `store:false`，未包含 SKU、数据库口令或 JWT；`AgentEngine` 下一轮只见摘要且本地 result 为 null；模型纯文本声称成功仍得到 CLARIFY、0 待办 | 尚未针对真实兼容供应商逐一测试 |
| 双端模型配置隔离 | Mango 与库存成品包分别指向本机不同的受控 Responses 端点，使用不同测试密钥和不同出站哨兵；每端先有 1 次成功调用。重启 Mango 且移除其模型密钥后，库存再成功调用一次；恢复 Mango 并关闭库存模型后，Mango 再成功调用一次。两端端点各累计 2 次，授权头全都只匹配本端密钥，请求体均 `store:false`、含本端哨兵、不含异端哨兵或两枚密钥；Mango 本机日志未检出两枚测试密钥 | 本机脚本在 Fruits 忽略目录 `.temp/agent-11f/DualModelAcceptance.ps1`、`ModelIsolationDisabled.ps1`，尚未整理成可移植验收套件；真实供应商和日志全链路未验证 |
| Redis 分实例隔离 | 专用 Mango Redis 36380 和库存 Redis 36381 使用不同随机测试口令。可移植原生 RESP 脚本连本端各自 `AUTH` 与 `PING` 成功，拿异端口令到对方实例各拒绝一次；在两端写入同名 90 秒合成键，分别读回本端不同值，互不覆盖 | 脚本与参数说明见 `acceptance/RedisIsolation.java`、`acceptance/README.md`；仅证明当前分实例、分凭据拓扑，不宣称共享 Redis ACL；真实令牌互换见下文 |
| 十组脚本与工具权限 | 10 个独立会话各 6 次模型请求、3 次工具调用，只产生 10 张待确认预览、0 张已提交待办；库存对 Mango 个人待办工具名的调用不能进入业务执行；viewer 只见查询工具，无授权用户在模型前被拒绝 | 已纳入本轮 30 项全量复跑 |
| 精确预览行数边界 | H2 业务服务实测完整 20 行可冻结预览；完整 21 行虽可查询，但不能直接创建预览，不会截断为 20 行 | 已纳入本轮 30 项全量复跑 |
| 历史权限重查 | 查询后将一行库存移至本人无权的 B 仓，旧历史整条隐藏；新聊天或预览不会凭旧展示取得额外权限 | 已纳入本轮 30 项全量复跑，历史场景使用 H2 |
| 同会话数据库租约 | V3.3 会话活动消息租约与代次校验：H2 中两个服务对象模拟不同实例，第二个消息在第一个模型调用期间返回忙且不调模型；租约过期接管后，旧模型查询与预览都不能落地、旧请求不能释放新租约。另用两份成品包和专用 MySQL/Redis 实测：首请求等待模型时第二实例返回 409，模型计数仍为 1；释放后同键重试 200；故障注入使租约过期后新实例接管，旧工具返回澄清且该会话结果版本、消息数不变 | 本机 HTTP 脚本在 Fruits 忽略目录 `.temp/agent-11f/LeaseHttpAcceptance.ps1`；尚未整理成可移植验收套件 |
| 幂等与故障 | 同消息号恢复原查询/预览不重调模型；同键异请求拒绝；MySQL 双服务实例 10 轮 20 并发预览与确认、1 轮 20 并发确认/取消均收敛；H2 注入第一条明细表不可用、第二条明细插入失败、操作回执更新失败，均原事务回滚，原 O 仍可确认。HTTP 代理丢弃 3 次已成功确认响应，按原 O GET 和重试；应用上下文重启后复验 3 份原回执。另指向不可达 Redis，三张成功回执仍可 GET，旧引用预览 409、无新操作。专用 MySQL 触发器令首条明细前等待并强杀成品应用进程，操作保持 PREPARED、0 待办/回执；重启后原 O 确认恰好 1 头 3 行 | 没有在首条明细之后及回执 UPDATE 期间分别强杀操作系统进程；这两个位置以同步 SQL 异常证明事务回滚。也未模拟提交前 TCP 中断 |
| Mango 后端 | 最终候选 Fruits `1350134` 在独立干净 worktree、rc.2 本地仓库与 Mockito Java agent 下执行排除两个公共模块的 `clean verify`：198 项，失败/错误 0，13 项沿用既有条件跳过；可执行包中两份公共 JAR 各一份，SHA-256 与冻结清单一致。专用 MySQL 运行空库→V19、V18→V19、重复迁移；专用 Redis 真实集成测试通过；双端 HTTP 验证异端工具拒绝和用户改角色后旧 JWT 401、新低权限 JWT 不能重放旧引用 | 普通工作树 `target` 有 Windows 文件锁时，未将失败打包计为候选；最终候选用独立干净检出生成。提取前旧包与最终候选 V19 操作升级/回退通过；v4 引用旧读返回 602，Onion 页面提示重查 |
| Onion | `pnpm typecheck` 通过；测试选择器与旧文案同步到现有界面后，Playwright 本机 Edge 的 18 项模拟接口用例和第 19 项隔离 Mango 真实登录与查询全部通过 | 候选包 19/19、旧包加新版引用提示 20/20；除真实查询一项外均为模拟接口；提交见 Onion `65da18d`、`6e86370` |

## 同一份公共实现的生产调用路径

| 公共能力 | Mango 路径 | 库存路径 | 已有证据 |
|---|---|---|---|
| `AgentEngine` / `AgentModelProjection` | Mango 会话编排及模型 Provider | `InventoryChatService` | 两端测试；库存 Provider 下一轮无本地结果、假成功不落单 |
| `AgentQueryEngine` / `AgentScopedReferenceStore` | `QueryDataAgentTool`、`RedisAgentResultReferenceStore` | `StockSnapshotQueryService`、`InventoryAgentConfig` | Mango 回归、库存真实 Redis、跨轮 107 对照；Mango v2 遗留读取仍限 Mango |
| `AgentContinuationPolicy` | `AgentSessionContextStore` | `InventoryResultSessionService` | Mango 回归与库存旧版本、撤权、取消测试 |
| `AgentOperationPolicy` | `AgentActionService` 个人待办 | `RestockOperationService` 补货待办 | 双端状态/幂等测试；库存真实 MySQL 并发与回滚 |
| `ResponsesProtocolAdapter` | `OpenAiResponsesAgentProvider` | `InventoryModelConfig` | 双端协议转换测试；库存实际 HTTP 模拟端点出站及回填 |

库存宿主的主要代码仍是库存 SQL/授权、会话持久化与租约、快照对照、本人待办事务和 HTTP 装配。模型循环、Responses 编解码、引用作用域算法和操作状态决策均来自冻结制品；库存没有第二套这些通用实现。会话持久化、Redis 端口实现和业务事务仍由宿主负责。是否继续抽取通用历史存储或自动装配，应在双项目真实运行数据和维护成本具备后评审，不能把库存表、事务与权限并入无业务依赖核心。V3.3 增加的租约属于宿主存储实现；核心不依赖表结构。

## 同 ID 双进程实测（已覆盖的子集）

专用 Mango 与库存成品包曾同时运行于 `127.0.0.1:35100/mango` 和 `127.0.0.1:35110/inventory`；各连自己的 MySQL、Redis，库存 Responses 指向 `127.0.0.1:35120` 受控模拟端点。同一合成用户 ID `42`，Mango 正向登录成功，`room` 聚合只得到该用户的 1 间房。库存用本项目 JWT 建会话，三轮真实 HTTP 分别得到 3、2 行及 2 行待确认预览；显式确认后按原操作号查得 `SUCCEEDED` 回执、17 件。模型端点记录 6 次请求，全部 `store:false`，请求体未包含 SKU 或测试密钥。Mango 令牌访问库存、库存令牌访问 Mango 均为 HTTP 401。首轮脚本不构造同号碰撞；一次 Mango 操作号探测只得到非成功结果，状态码未可靠采集，不能作为隔离证据。后续独立夹具已补足相同用户 ID 下同 session UUID、消息号和操作 UUID 的真实碰撞证据。脚本在 Fruits 忽略目录 `.temp/agent-11f/DualAcceptance.ps1`，服务停机后需要按记录重新启动；该临时脚本不是交付制品。

随后用两库合法合成夹具把两端用户 `42` 的会话 UUID 设为同一值，两端各写 `collision-msg`，并在两端放入同一个操作 UUID。真实 HTTP 正向读取显示 Mango 历史只含 `MANGO_ONLY_MARKER`，库存该会话的查询历史为空；同号操作在库存为已成功的 17 件补货待办，在 Mango 为待确认的个人待办。只向 Mango 发确认后，Mango 的同号操作变为 `SUCCEEDED`，库存的状态和原 todoId 均不变。再分别停止库存、Mango 应用进程：存活端都能读取自己的成功回执。夹具首次用数据库 `NOW()` 设置过期时间，因隔离库和应用时区不同而得到 `EXPIRED`；修正夹具过期时间后重跑，以上断言通过。夹具与断言脚本在忽略目录 `.temp/agent-11f/CollisionFixture.java`、`CollisionAcceptance.ps1`、`ProcessIsolation.ps1`，尚未整理成可移植交付套件。

对同号成功操作再次做他人访问负例：Mango 本端用户 42 和库存用户 42 均可正向读取；Mango 的另一个管理员、库存的 viewer 43 分别尝试 GET、确认、取消，Mango 返回 `success=false` 且无操作数据，库存返回 HTTP 409 且无回执，原所有者的成功回执不变。另在两套隔离库构造同一新操作 UUID 的待确认预览：两端各能读取自己的 `PREPARED`；Mango 取消后库存仍 `PREPARED`，库存再取消后 Mango 仍保持 `CANCELLED`，两库操作数量和库存待办数量均未增加。脚本在 Fruits 忽略目录 `.temp/agent-11f/OtherOwnerAcceptance.ps1`、`CancelCollisionAcceptance.ps1`；仅为本次隔离环境的夹具证据。

数据库账号也已改用隔离测试专号：Mango MySQL 实例只建立 `mango_it` 并授权本实例 `fruits_agent_it` 库，库存实例只建立 `inventory_it` 并授权本实例 `inv_agent_it` 库。JDBC 实测两次本库 `flyway_schema_history` 可读，两次拿异端账号连另一实例均以 SQLState `28000` 拒绝；两份成品包再以专号启动，双方 HTTP 成功查得原业务回执。随机测试口令只在忽略目录 `db-users.env`，不进入文档或构建包。该证据证明当前“分 MySQL 实例、分账号”拓扑，不能推论共享 MySQL 实例的 ACL。

异端工具注入也经两端真实 HTTP 验证：受控模型先向 Mango 请求 `query_stock`，向库存请求 `prepare_personal_todo`，再谎称“已创建业务单”。模型初始工具清单分别含本端 `query_data`、`query_stock`，不含异端工具；两边各经历 2 次模型请求、1 次被拒工具调用，最终查询与预览均为空，两库操作数和库存待办数均不变。原 Mango 页面文字仍透传模型的虚假成功，本轮已在 Fruits `86f68c1` 修复：本轮有工具调用且全部失败时改为明确未执行；新增回归与临时分类成品包复测通过。库存端原有澄清行为维持。脚本在 Fruits 忽略目录 `.temp/agent-11f/ForeignToolAcceptance.ps1`，尚未移入可移植验收套件。

## 尚未达到的 11F/11G 门槛

### 补测：真实引用与 Onion 浏览器

两应用以各自成品 JAR、专用 MySQL/Redis、独立 JWT 及本机模拟 Responses 端点运行时，用真实 HTTP 生成短期引用。Mango 用户 42 通过模型工具 `query_data` 查询 `room.roomId` 生成 v4 查询集合令牌，本端同会话引用查询返回 1 行；库存用户 42 通过 `query_stock` 生成逐行令牌，本端查询返回 3 行（续问 2 行）。互换令牌、跨会话及用户、错误实体字段均被拒；改用已登记的同义字段 `room.id` 允许通过是预期语义。Mango 用户类型修改撤销旧令牌、新低权限令牌不能复用旧引用另有隔离 HTTP 验证；库存授权版本变化和自然 TTL 到期也已真实 HTTP 验证。脚本位于 Fruits 忽略目录 `.temp/agent-11f/ReferenceExchange.ps1`，不包含在交接包。

恢复权限后，用本机 Edge 对正在运行的隔离 Mango 后端重跑 Onion `e2e/agent-session.spec.ts`：19/19 通过，其中 18 项页面模拟接口用例、1 项真实登录并调用 Mango `query/data` 的用例；真实用例返回本人房间汇总 1 行，账单与关联查询也通过。该结果不等于库存前端验收，库存按方案无前端。

库存授权版本实测：合成用户 44 保持 `stock_planner` 角色和 B 仓授权，先查询 1 行生成逐行引用，再仅将该测试授权的 `auth_version` 从 1 改为 2。原会话、原结果版本与原令牌尝试预览返回 HTTP 409，未创建补货单；测试库中的用户 44 授权版本保持 2，供后续测试按当前状态读取。脚本在 Fruits 忽略目录 `.temp/agent-11f/GrantVersionReference.ps1`。

库存关闭开关的回滚演练：先在正常成品包创建一张 3 行 `PREPARED` 预览，再停止该应用，使用同一数据库与 Redis、同一成品包以 `INV_RESTOCK_ENABLED=false`、`INV_AGENT_ENABLED=false` 和模型停用模式启动。原预览 GET 仍为 `PREPARED`，确认返回 HTTP 409，复查仍为 `PREPARED`；旧 `SUCCEEDED` 操作号仍能 GET 到原回执、总件数 17。该演练验证了配置回滚时的写入拦截及回执读取，与下文 Mango 旧版本包回退和缓存滚动演练相互独立。脚本在 Fruits 忽略目录 `.temp/agent-11f/InventoryRollback.ps1`。

自然 TTL 重放实测：在两应用均重新启用相关能力后，保留同一轮真实 HTTP 生成的 Mango v4 查询集合令牌与库存逐行令牌，等待 319 秒（核心令牌 TTL 为 300 秒）。Mango 原用户、原会话、原字段的引用查询返回 `success=false`；库存原用户、原会话、原结果版本的补货预览返回 HTTP 409。这里没有手动删 Redis 键或改时钟。脚本在 Fruits 忽略目录 `.temp/agent-11f/ExpiredReference.ps1`。

双向进程独立主例：停止 Mango 应用进程及其本机模型模拟端点后，库存独立完成 M1=3、M2=2、M3=2 行待确认预览、用户显式确认及 17 件成功回执，库存模型端点恰好 6 次调用；停库存应用进程及其模型端点后，Mango 独立完成模型 `query_data` 工具查询，得到当前用户 1 行房间编号和本端短期引用，Mango 模型端点恰好 2 次调用。脚本分别在 Fruits 忽略目录 `.temp/agent-11f/InventorySolo.ps1` 与 `MangoSolo.ps1`。这两次是应用进程停机隔离，数据库、Redis 单端故障隔离另测。

基础设施隔离补测：暂停 Mango 专用 MySQL 与 Redis 容器期间，库存三轮仍为 3/2/2 行，确认回执 17 件，模型 6 次；暂停库存专用 MySQL 与 Redis 容器期间，Mango 仍得到 1 行房间与本端引用，模型 2 次。两次均在 `finally` 中解除暂停，并核对容器运行。库存模型端点单独关闭、Mango 端可调用以及反方向已在上文“双端模型配置隔离”验证。

故障演练中的环境事故与恢复：首次用 `docker stop` 停专用库存 MySQL/Redis 时，未先核对其 `AutoRemove=true`，停止后两容器及匿名数据卷被自动删除，`docker start` 无法恢复。Mango 在库存基础设施离线期间仍完成 1 行房间查询与 2 次模型调用，但原库存测试库中的会话、操作及回执不再存在。随后用相同本机端口和**具名卷**重建两容器；库存 MySQL 从空库重新应用 7 个 Flyway 迁移到 V3.3，重新建立 `inventory_it` 专号、3 条合成授权和 6 行库存。重建命令第一次传入 Redis 口令时出现 PowerShell 拼接变量解析错误，表现为查询有行但无引用、分 Redis 验收失败；修正容器口令后，`ownAuth=2 crossAuthDenied=2 sameKeyIndependent=true` 通过，库存成品包重新完成 3/2/2 行、用户确认、17 件回执。用本地制品包、新缓存和当前专用 MySQL/Redis 再跑 `mvn clean verify`，H2 26 项与 MySQL/Redis 4 项均失败 0、错误 0、跳过 0。旧库操作号只属于删除前的历史证据，后续测试不得假设它们仍存在；本段不把环境事故当作产品测试通过。

Mango 包回退与缓存格式：从提取前提交 `c9c921f` 建立独立干净检出并 `clean package` 生成旧完整运行包，以同一专用 Mango MySQL V19、Redis 和合成用户 42 启动。旧包生成两张独立 `PREPARED` 个人待办与一张 `SUCCEEDED`；切换到当前候选包后，旧预览仍可读取并确认，重复确认返回同一资源号，旧成功回执资源号不变；候选包再创建并确认一张。切回旧包后，剩余旧预览也能确认且重复确认资源号不变，候选包的成功回执仍可读；数据库中本轮 `11F-` 合成待办恰好 4 张。旧包从聊天工具生成 v2 房间引用并可本端读取；候选包能读取该 v2 引用并生成 v4；旧包直接消费 v4 时拒绝但返回通用代码 602。为避免页面显示笼统系统异常，Onion `6e86370` 对带 v4 引用的翻页 602 显示“请重新查询”，`pnpm typecheck`、lint-staged 和本机 Edge 20/20 项通过，其中 1 项真实连接隔离旧 Mango；历史恢复原已有重新查询提示。实际旧包用同一会话恢复聊天时，没有把 v4 令牌送进两次模型请求，而是重新查询 1 行并生成旧格式令牌。**直接调用旧 HTTP 查询 API 仍只会得到 602**；接入方回退时须丢弃新版短期引用，重新查询，不得把 602 当成查询成功。旧包构建本次跳过测试，候选包完整回归见上文；回退时不删除 V19 表或成功回执。脚本在 Fruits 忽略目录 `.temp/agent-11f/MangoRollback.ps1` 与 `MangoCacheRoll.ps1`。

Mango 用户角色撤销补测：复核 `AuthenticationFilter` 后确认角色来自签发时 JWT，`TokenService.parseAccessToken` 在每次请求查 Redis `tokenVersion`，但原 `UserServiceImpl.modify` 改类型或启用状态时未提升该版本。Fruits `1350134` 在这两种变化后失效旧会话，普通资料编辑不额外注销；4 项定向单测通过。以 `1350134` 干净检出和冻结公共制品运行 `clean verify`：Mango 198 项，失败/错误 0、既有条件跳过 13。隔离 Mango 成品包、MySQL V19、Redis 上，合成用户 42 初始房间查询 1 行；超级管理员把该用户从原 `all` 类型改为 `tenant` 后，**旧令牌 HTTP 401**，新租户令牌不能重放原房间引用；`finally` 恢复原类型与状态，再登录核对用户类型 0、状态 1。该验证走真实资料修改 API，不是直接改库；隔离数据库中无生产用户。新版候选包下 Onion Edge `agent-session.spec.ts` 20/20 通过，其中一项真实连接该 Mango 后端。首次无提升权限运行 Edge 时浏览器启动即失败，13 项未进入页面即终止，不记产品失败；提升权限复跑 20/20。随后用旧 `c9c921f` 包创建两张待确认和一张已成功的合成个人待办，切到 `1350134` 后确认一张旧预览并重复确认同资源号、读取旧成功回执，再创建并确认一张候选预览；切回旧包后确认剩余旧预览并重复确认同资源号，候选成功回执仍可读。新候选的双向包切换也通过，旧包构建仍未重新执行旧源码测试。

确认响应丢失恢复：新增 `ResponseDropRecoveryMySqlIT`，用独立随机 project、JWT、真实 MySQL/Redis 和本机 Responses 模拟端点生成一行完整查询，再为同一结果建立 3 个不同请求键的待确认操作。测试代理只转发显式确认；收到上游 200 和回执后才向客户端返回合成 502。每次 502 后按**原操作号** GET 并确认同一 O 重试返回原回执；关闭并重建应用上下文后，再分别 GET 和重试 3 个 O。模型始终只调用 2 次，库存待办恰好 3 头 3 行，孤儿行 0，失败/错误/跳过均为 0。不同请求键表示 3 次独立用户意图，本用例证明各意图内部重试幂等，不声明跨意图去重。测试结束按随机 project 清理夹具；它不依赖 Mango 数据或真实模型。此处模拟的是已收到上游 200 后丢失响应；现有事务/并发测试覆盖同步异常，事务中杀进程和提交前断网仍需另测。

Redis 断连组合：同一测试在正常重启验证后再次关闭应用上下文，将本应用 Redis 指向不可达的 `127.0.0.1:1` 再启动；三张原 `SUCCEEDED` 操作均可通过 HTTP GET 取得与提交时一致的回执。携带断连前旧查询引用尝试新预览得到 HTTP 409，MySQL `inv_operation` 和 `inv_todo` 仍各为 3，模型调用次数未增加。该分支证明 Redis 不可达时不从失效引用扩大查询，也不影响已提交回执读取；它不模拟真实 Redis 容器重启时的连接池恢复。

真实 Redis 重启续问：库存正式成品包与本机模型模拟端点保持运行，M1 查询 3 行并产生真实引用；核对专用 `inventory-agent-redis-11f` 为 `AutoRemove=false`、具名卷、运行中，重启该 Redis 容器后，不重启库存应用，用原会话和结果版本完成 M2=2 行、M3=2 行预览、用户显式确认及 17 件原回执，模型累计 6 次调用。该演练覆盖应用连接池在本机 Redis 短暂重启后继续使用原引用；它不模拟 Redis 数据丢失。前一段的不可达端口测试独立覆盖 Redis 无法恢复时的拒绝与回执读取。

库存事务故障时点：`RestockOperationServiceTest` 在隔离 H2/MySQL 模式库中用仅测试类的触发器使第二条待办明细插入失败，此时第一条已插入；另在状态和回执更新前抛错，此时待办头与两条明细均已插入。两次原事务都回滚到 0 头、0 行、原操作 `PREPARED`，移除故障后沿同一 O 确认得到一张完整待办及 17 件回执。原有“明细表不可用”用例覆盖写头后第一条明细失败。上述是数据库语句异常，不等于操作系统在任意指令处杀进程。

运行包进程中断：先尝试对 `inv_todo_line` 加表锁，MySQL 实际把确认请求挡在**头表** `INSERT` 的元数据锁，锁释放后请求返回 200；这轮不作为写头后杀进程证据。随后在专用库存 MySQL 临时创建首条明细插入前 `SLEEP(120)` 的触发器，`information_schema.PROCESSLIST` 证实确认事务停在该触发器，即待办头已执行但尚未插入明细。强制停止已从启动日志核对 PID 的库存 Java 进程后，客户端连接被关闭；删触发器并把 `log_bin_trust_function_creators` 从临时 1 恢复原 0。主库对原 O 核对为 `PREPARED`、todo_id 空、receipt 空、待办头 0。重启同一成品包后，原 O GET 仍 `PREPARED`，同 O 确认及重复确认得到同一 todoId；主库为 `SUCCEEDED`、回执存在、该 O 恰好 1 头 3 行。脚本仅在 Fruits 忽略目录 `.temp/agent-11f/KillTransactionAcceptance.ps1`，触发器和应用进程均已清理。此演练证明**首条明细前**杀进程能回滚；第一条明细后与回执更新前的故障仍由上段同步异常测试覆盖，未逐个做进程杀断。

2026-12-21 用户调整本步验收范围：真实模型中文用例**跳过**，不记通过；11G 使用可搬运的本地 Maven 文件仓库，不等待内部制品库地址。隔离四容器此前用于验收；本机测试应用、模型模拟端点、四个专用容器、两只库存具名卷和 Docker 网络现已全部核对清理。日志和验收制品留在各仓库忽略的 `.temp/` 或 `.local/`。

本地包在工作区 `agent-local-release/agent-0.2.0-rc.2/`，压缩包为工作区 `agent-local-release/agent-0.2.0-rc.2.zip`。`README.md`、`settings.xml` 与 `com/` Maven 树随包交付。复制到独立目录、设置 `AGENT_LOCAL_REPO_URI` 后，以全新 `.local/local-release-m2` 缓存执行库存 `package -DskipTests` 成功；缓存 `_remote.repositories` 对两份 JAR/POM 均指向 `agent-local-release`，两个缓存 JAR 的 SHA-256 与冻结清单一致。这是本地目录读包的实际验证；此前的 B0/B1 双空缓存、缺件负例和全量测试记录仍分别有效。

11G 本地 ZIP 已加入 `consumer/` 最小消费者和接入 README，不包含消费工程的 `target` 或 `.acceptance-m2`。最终 ZIP SHA-256 为 `F0A6ECD44B4ED07861DB4D6763ED6062817F97F54B336420F149DC1F5B510CC3`，共 30 个 ZIP 条目。把最终 ZIP 另解压到库存项目忽略目录 `.local/zip-extract-11g`，在该目录用全新 `.consumer-m2` 缓存执行 `consumer` 的 `clean verify`：1 项通过，失败/错误/跳过 0。两份公共 JAR/POM 的 `_remote.repositories` 均为 `agent-local-release`，SHA-256 分别与冻结清单四项一致。该测试不使用 Fruits reactor 或生产者 Maven 缓存；尚未在另一台机器由第三人复跑。具体命令见 [11G 交接说明](11G-handoff.md)。

再用同一**解压后的 ZIP** 作为库存 Maven 文件仓库、另一份全新 `.local/zip-inventory-m2` 缓存，连接现有专用库存 MySQL/Redis 执行库存 `clean verify`；增加故障时点后复跑为 33 项，失败/错误/跳过 0。缓存中两个 GAV 的 JAR/POM 来源各自指向 `agent-local-release`，JAR 摘要与冻结清单一致；新 `inventory-demo-0.1.0.jar` 的 `BOOT-INF/lib` 中 `agent-core` 和 `agent-responses` 各一份。它证明当前机器从**最终 ZIP** 出发可以完成最小 B1 和库存主例，仍不等同于另一台机器第三人复现。

1. 已完成同 userId=42 的双进程正例、双向令牌 401、同 sessionId/clientMessageId/操作 UUID 碰撞、双向停一端读取原回执、专号数据库账号交叉拒绝、两个独立模型模拟端点及单端配置关闭后反测、异端工具拒绝、Redis 分实例凭据与同名键隔离、他人单拒绝及同号取消互不影响；真实引用令牌互换及跨项目、跨用户、跨会话、错误语义字段已补测；真实 HTTP 的同角色授权版本变化、自然 TTL 到期和 Mango 用户类型变化后旧令牌失效均已补测。写头后首条明细插入前杀库存应用进程，主库回滚原事务，重启用原 O 确认收敛为一张完整待办。共享 Redis ACL 不是当前分实例拓扑的验收结论，若未来要支持共享实例须另测。所有第 11 步专用容器、卷和网络已清理。
2. 用户明确跳过真实模型中文三组及拒绝用例；这些用例标记“跳过，未验证”，模拟端点结果不当作真实模型通过。
3. 用户将交付方式改为本地制品包。包已生成并由库存项目用新缓存消费；搬到另一台机器后的第三方独立复现仍待实际执行。内部只读仓库不再作为本步门槛。
4. Onion 20 项已用 Edge 全部通过，其中 1 项对接隔离 Mango `35100` 和合成账号 42，完成真实登录、查询和断言。V19 旧单升级回退、最终 Mango 候选 `1350134` 的 V19 个人待办双向切换以及 v2/v4 缓存滚动均已补测；旧包直接查询新版引用仍返回通用 602，页面翻页已提示重查；双进程停机已验证原回执读取，且双向停一端后另一端模型主例通过。剩余正式门槛仅包括用户明确跳过的真实模型中文验收，以及尚未在另一台机器重复的第三人交接；本地文件仓库和独立库存消费者已通过本机全新缓存验证。

## 需要用户提供的外部条件

当前无须用户提供真实模型凭据或内部 Maven 仓库。四个专用测试容器已核对可访问；执行方继续完成适用的隔离、回滚和页面验收，随后核对并清理 `mango-agent-it-11f`、`inventory-agent-it-11f`、`mango-agent-redis-11f`、`inventory-agent-redis-11f` 及网络 `agent-11f-net`。如独立搬运到另一台机器的验证需要用户指定目标机器，再报告具体缺口。

## 启用与回退边界

库存默认关闭新聊天和补货写入。需要先在独立 MySQL 执行并核验 V1–V3.3 迁移，再配置库存专用数据库、Redis、JWT 和模型变量，启动新包。`INV_RESTOCK_ENABLED=false` 停止新预览与确认，已提交回执仍可 GET；`INV_AGENT_ENABLED=false` 停止新聊天，不影响操作查单。库存无旧业务包时回退为关闭写入、保留只读查回执并对账；不删除迁移、业务待办或成功回执。Mango 旧包与候选包的 V19 操作升级回退已在隔离库演练；切回旧包前应阻止新 v4 引用进入页面查询，旧聊天会清除无效引用，页面遇到旧包 602 会提示重新查询。直接 API 调用方须自行按失败重查。
