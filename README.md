# Inventory Demo Agent

独立于 Fruits reactor 的库存验证项目。已完成 11C 查询、11D 续问、11E 本人补货待办操作，以及 11F 的库存 HTTP 主链：从独立 `agent-core`、`agent-responses` 0.2.0-rc.2 制品消费公共实现，包含库存 V1–V3.3 迁移、JWT 受众验证、仓库授权、固定低库存 SQL、短期精确结果引用、会话版本、预览、确认、取消与持久回执。双项目剩余验收见 [11F 本地验证记录](docs/11F-local-validation.md)。本步经用户决定跳过真实模型，制品采用本地交付。

## 构建与配置

Java 21、Maven 3.9。可搬运的本地候选制品包位于工作区 `../agent-local-release/agent-0.2.0-rc.2/`，ZIP 和接入说明也在 `../agent-local-release/`。运行 Maven 时设置 `AGENT_LOCAL_REPO_URI` 指向解压后的仓库根目录，再用包内 `settings.xml`。不能把生产者源码或本机已安装的同版 JAR 作为独立接入依据。候选摘要见 Fruits 的 `zzDocs/业务Agent/10-11B4-rc2-制品重冻记录.md`。

运行环境需要独立的 MySQL 8 数据库、Redis、JWT 发行方及至少 32 字节的 Base64 HS256 验签密钥。配置仅从 `INV_DB_URL`、`INV_DB_USER`、`INV_DB_PASSWORD`、`INV_REDIS_URL`、`INV_JWT_ISSUER`、`INV_JWT_AUDIENCE`、`INV_JWT_SECRET_BASE64` 等库存前缀变量读取。不得复用 Mango 的模型密钥、用户令牌或数据库。正式运行默认关闭 Flyway，迁移作业单独设置 `INV_FLYWAY_ENABLED=true`，按 V1–V3.3 核验 `flyway_schema_history` 后再用最小权限业务账号启动。V3.3 在会话表增加活动消息、十分钟租约和递增代次；旧版运行包不读取新增列，新包须先执行迁移。模型和写入开关默认关闭。

测试可执行 `mvn verify`。H2 MySQL 模式单测验证迁移、M1 三行结果、独立 SQL 对照、A/B 仓隔离、无授权拒绝、核心模型输入只含摘要以及 JWT 发行方和受众。只有显式提供 `INV_IT_JDBC_URL`、`INV_IT_DB_USER`、`INV_IT_DB_PASSWORD` 时，集成测试才会连接隔离 MySQL 8，验证 V1–V3.3、M1/M2，以及两个库存实例同时发起预览、确认和取消。只有显式提供 `INV_IT_REDIS_PORT`、`INV_IT_REDIS_PASSWORD` 时，`InventoryReferenceRedisIT` 才验证真实 Redis 的项目、授权版本和 TTL 隔离。测试使用随机项目名，结束后只清理该项目数据；不要指向共享或生产库。测试凭据放在 `.local/` 或作业密钥中，目录已忽略。

## 查询边界

`StockQueryTool` 仅接受可用件数上限，始终强制低库存条件。核心字典登记 `stockId`、`available`、`suggested`、`low`，Mango 的实体和字段没有进入库存项目。`StockQueryDataSource` 只接受固定投影和排序，SQL 参数绑定，并用当前 `inv_grant` 对项目、本人、仓库和角色逐行授权。模型无权传入仓码、用户、项目或 SQL。授权角色每次从数据库取，不从模型消息或 JWT 的任意角色字段取。库存引用由核心 `AgentScopedReferenceStore` 负责令牌、作用域、TTL 与编号校验，当前 Redis 适配只提供原子创建、读取和 JSON 编解码。

11D 的 `InventoryResultSessionService` 在发布新结果时使用代数 CAS，旧引用先失效，只有完整精确结果才可供续问；以当前授权版本重查，取消和删除会话使旧结果失效。V3.3 起，每个会话在模型调用前由数据库认领一个活动消息；另一实例收到同会话消息时返回忙，十分钟后可接管，旧代次不得写查询或预览，也不能释放新认领。库存服务先由核心解析精确引用，再以可信 ID 列表执行固定 SQL，模型不能把令牌当成 `AgentQuerySpec.references` 直接注入。11E 的操作表保存冻结快照、授权版本、状态和回执，确认使用核心 `AgentOperationPolicy` 决策并在同一事务写入本人待办和回执，重复请求只读原回执。删除会话取消未提交预览，成功回执仍可查。

JWT 鉴权入口位于应用 context path `/inventory` 下：`POST /agent/sessions`、`GET /agent/sessions`、`GET /agent/sessions/{sid}/messages`、`DELETE /agent/sessions/{sid}` 管理本人会话；`POST /agent/chat` 接收 `{sessionId,clientMessageId,message,continueSession,baseResultVersion}`；`POST /agent/chat/{clientMessageId}/cancel` 的请求体为 `{sessionId}`。`POST /agent/actions/operations` 接收 `{sessionId,clientMessageId,resultVersion,referenceToken}`；`GET /agent/actions/operations/{id}` 查状态与回执；`POST /agent/actions/operations/{id}/confirm` 和 `/cancel` 只接受用户显式调用。模型仅能触发查询和预览。`INV_AGENT_ENABLED` 控制新聊天；`INV_RESTOCK_ENABLED` 控制预览和确认；关闭时 GET、取消及已提交回执仍可用。同消息号同请求重试优先恢复数据库中的原查询或操作状态，不再调用模型。

模型模式设为 `INV_MODEL_MODE=responses` 时，必须同时提供独立的 `INV_MODEL_BASE_URL`、`INV_MODEL_NAME` 和 `INV_MODEL_API_KEY`；端点须为 HTTPS 或本机隔离模拟服务。未配置时保持默认 `disabled`。本地模拟端点与脚本 Provider 验证协议和确定性业务结果，不能替代真实模型中文理解验收。完整本地证据与剩余验收条件见 [11F 本地验证记录](docs/11F-local-validation.md)。

第三人按本地 ZIP、独立缓存及专用 MySQL/Redis 复现最小消费者与库存主例，见 [11G 交接说明](docs/11G-handoff.md)。分实例 Redis 凭据与同名键验收脚本见 [acceptance 说明](acceptance/README.md)。
