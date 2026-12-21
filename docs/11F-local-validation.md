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
| 库存 `mvn clean verify` | 原全量 22 项，失败 0、错误 0、跳过 0；其中 MySQL 8、Redis 7 条件集成测试实际启用。新增契约与历史权限用例后，无 Docker 的 `clean verify` 为 27 项中 23 项通过、4 项外部集成测试按条件跳过，失败/错误 0 | 新增后的 MySQL/Redis 全量复跑仍待审批恢复；真实模型未启用 |
| 三轮 HTTP 主例 | JWT → `/inventory/agent/chat` → Responses 本机模拟端点 → MySQL/Redis → 待确认预览 → 用户单独确认 → 原回执 GET；M1 三行，M2 两行且不含轮间新增行，M3 预览 2 行 17 件；6 次模型请求、3 次工具调用、待确认前 0 待办、确认后 1 待办 | 模拟端点按脚本选工具，不证明真实模型中文理解 |
| 出站与假成功 | 六次协议请求均为 `store:false`，未包含 SKU、数据库口令或 JWT；`AgentEngine` 下一轮只见摘要且本地 result 为 null；模型纯文本声称成功仍得到 CLARIFY、0 待办 | 尚未针对真实兼容供应商逐一测试 |
| 十组脚本与工具权限 | 10 个独立会话各 6 次模型请求、3 次工具调用，只产生 10 张待确认预览、0 张已提交待办；库存对 Mango 个人待办工具名的调用不能进入业务执行；viewer 只见查询工具，无授权用户在模型前被拒绝 | 新增用例已单独通过，外部集成套件尚未全量复跑 |
| 精确预览行数边界 | H2 业务服务实测完整 20 行可冻结预览；完整 21 行虽可查询，但不能直接创建预览，不会截断为 20 行 | 新增用例已单独通过，外部集成套件尚未全量复跑 |
| 历史权限重查 | 查询后将一行库存移至本人无权的 B 仓，旧历史整条隐藏；新聊天或预览不会凭旧展示取得额外权限 | H2 用例通过，真实 MySQL 复跑待审批恢复 |
| 幂等与故障 | 同消息号恢复原查询/预览不重调模型；同键异请求拒绝；MySQL 双实例 10 轮 20 并发预览与确认、1 轮 20 并发确认/取消均收敛；明细插入失败回滚头与回执；授权版本变化、改库存、取消、删除会话阻断旧预览 | 故障注入矩阵尚未逐点全跑；提交结果未知、进程重启、停 Redis 等外部恢复仍待演练 |
| Mango 后端 | 使用 rc.2 候选仓库与 Mockito Java agent 跑 `mango-backend` 回归：193 项，失败/错误 0，13 项沿用条件跳过 | 未执行真实 Mango HTTP、双进程与旧包回退 |
| Onion | `pnpm typecheck` 通过；测试选择器与旧文案同步到现有界面后，Playwright 本机 Edge 的 18 项模拟接口用例全部通过；第 19 项需要本机真实 Mango 登录，当前未通过 | 页面模拟用例不能替代真实 Mango API；修正已在 Onion `65da18d` 提交 |

## 同一份公共实现的生产调用路径

| 公共能力 | Mango 路径 | 库存路径 | 已有证据 |
|---|---|---|---|
| `AgentEngine` / `AgentModelProjection` | Mango 会话编排及模型 Provider | `InventoryChatService` | 两端测试；库存 Provider 下一轮无本地结果、假成功不落单 |
| `AgentQueryEngine` / `AgentScopedReferenceStore` | `QueryDataAgentTool`、`RedisAgentResultReferenceStore` | `StockSnapshotQueryService`、`InventoryAgentConfig` | Mango 回归、库存真实 Redis、跨轮 107 对照；Mango v2 遗留读取仍限 Mango |
| `AgentContinuationPolicy` | `AgentSessionContextStore` | `InventoryResultSessionService` | Mango 回归与库存旧版本、撤权、取消测试 |
| `AgentOperationPolicy` | `AgentActionService` 个人待办 | `RestockOperationService` 补货待办 | 双端状态/幂等测试；库存真实 MySQL 并发与回滚 |
| `ResponsesProtocolAdapter` | `OpenAiResponsesAgentProvider` | `InventoryModelConfig` | 双端协议转换测试；库存实际 HTTP 模拟端点出站及回填 |

库存 15 个生产 Java 文件约 1260 行非空内容，6 个 SQL 文件约 114 行非空内容。主要宿主代码是库存 SQL/授权、会话持久化、快照对照、本人待办事务与 HTTP 装配。模型循环、Responses 编解码、引用作用域算法和操作状态决策均来自冻结制品；库存没有第二套这些通用实现。会话持久化、Redis 端口实现和业务事务仍由宿主负责。是否继续抽取通用历史存储或自动装配，应在双项目真实运行数据和维护成本具备后评审，不能把库存表、事务与权限并入无业务依赖核心。

## 尚未达到的 11F/11G 门槛

1. 未同时启动真实 Mango 与库存成品包，也未在同 userId、sessionId、clientMessageId、操作 UUID 下做第 7 节双向 HTTP、数据库账号、模型端点、密钥和缓存 ACL 碰撞测试；现有单端隔离和 Mango 单测不能代替这组证据。为此已启动四个专用数据库/Redis 容器，但后续 Docker 操作被自动审批以“工作区额度不足”拒绝；这属于审批故障，并非对操作安全性的判定。恢复后须先核对这些容器，再继续验收或清理。
2. 未取得真实模型的隔离凭据、端点和外发授权，中文三组及拒绝用例标记“未验证”；模型脚本成功不能记为真实模型通过。
3. 内部只读制品地址和第三人独立下载未验证；当前只有本地候选文件仓库。版本冻结与空仓构建已通过，不能将本地路径写成正式接入地址。
4. Onion 的 18 项模拟页面回归通过，第 19 项真实 Mango API 因独立后端未持续运行而未通过。隔离 Mango 测试库已由候选包成功迁移至 V19，进程曾启动，但未完成合成账号与双进程联测。V19 旧单升级回退、V2/V3 缓存滚动兼容和双进程停机演练未完成。按原方案第 10 节，这些项目维持 11F 阻断状态，11G 最终交接不得标“完成”。

## 启用与回退边界

库存默认关闭新聊天和补货写入。需要先在独立 MySQL 执行并核验 V1–V3.2 迁移，再配置库存专用数据库、Redis、JWT 和模型变量，启动新包。`INV_RESTOCK_ENABLED=false` 停止新预览与确认，已提交回执仍可 GET；`INV_AGENT_ENABLED=false` 停止新聊天，不影响操作查单。库存无旧业务包时回退为关闭写入、保留只读查回执并对账；不删除迁移、业务待办或成功回执。Mango 候选异常时按 Fruits 原记录切回原运行包，本步未实测升级回退，不能宣称已演练。
