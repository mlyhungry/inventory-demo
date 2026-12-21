# Inventory Demo Agent

独立于 Fruits reactor 的库存验证项目。已完成 11C 查询基础和 11D 服务层续问：从独立 `agent-core`、`agent-responses` 0.2.0-rc.2 制品消费公共实现，包含库存 V1/V2/V2.1 迁移、JWT 受众验证、仓库授权、固定低库存 SQL、只读工具、短期精确结果引用、会话版本和历史恢复。11E 待办确认尚未接入，HTTP 业务入口尚未开放。

## 构建与配置

Java 21、Maven 3.9。当前候选制品只在 Fruits 工作区的隔离文件仓库；运行 Maven 时用外部 settings 指向该仓库，不能把生产者源码或本机已安装的同版 JAR 作为独立接入依据。候选摘要见 Fruits 的 `zzDocs/业务Agent/10-11B4-rc2-制品重冻记录.md`。

运行环境需要独立的 MySQL 8 数据库、Redis、JWT 发行方及至少 32 字节的 Base64 HS256 验签密钥。配置仅从 `INV_DB_URL`、`INV_DB_USER`、`INV_DB_PASSWORD`、`INV_REDIS_URL`、`INV_JWT_ISSUER`、`INV_JWT_AUDIENCE`、`INV_JWT_SECRET_BASE64` 等库存前缀变量读取。不得复用 Mango 的模型密钥、用户令牌或数据库。正式运行默认关闭 Flyway，迁移作业单独设置 `INV_FLYWAY_ENABLED=true`，按 V1、V2、V2.1 核验 `flyway_schema_history` 后再用最小权限业务账号启动。模型和写入开关默认关闭。

测试可执行 `mvn verify`。H2 MySQL 模式单测验证迁移、M1 三行结果、独立 SQL 对照、A/B 仓隔离、无授权拒绝、核心模型输入只含摘要以及 JWT 发行方和受众。只有显式提供 `INV_IT_JDBC_URL`、`INV_IT_DB_USER`、`INV_IT_DB_PASSWORD` 时，`StockQueryMySqlIT` 才会连接隔离 MySQL 8 并验证 V1/V2/V2.1 与相同的 M1/M2 查询。只有显式提供 `INV_IT_REDIS_PORT`、`INV_IT_REDIS_PASSWORD` 时，`InventoryReferenceRedisIT` 才验证真实 Redis 的项目、授权版本和 TTL 隔离。测试使用随机项目名，结束后只清理该项目数据；不要指向共享或生产库。测试凭据放在 `.local/` 或作业密钥中，目录已忽略。

## 查询边界

`StockQueryTool` 仅接受可用件数上限，始终强制低库存条件。核心字典登记 `stockId`、`available`、`suggested`、`low`，Mango 的实体和字段没有进入库存项目。`StockQueryDataSource` 只接受固定投影和排序，SQL 参数绑定，并用当前 `inv_grant` 对项目、本人、仓库和角色逐行授权。模型无权传入仓码、用户、项目或 SQL。授权角色每次从数据库取，不从模型消息或 JWT 的任意角色字段取。库存引用由核心 `AgentScopedReferenceStore` 负责令牌、作用域、TTL 与编号校验，当前 Redis 适配只提供原子创建、读取和 JSON 编解码。

11D 的 `InventoryResultSessionService` 在发布新结果时使用代数 CAS，旧引用先失效，只有完整精确结果才可供续问；以当前授权版本重查，取消和删除会话使旧结果失效。库存服务先由核心解析精确引用，再以可信 ID 列表执行固定 SQL，模型不能把令牌当成 `AgentQuerySpec.references` 直接注入。H2、MySQL 和 Redis 测试覆盖跨轮筛选、后添库存行不进入旧结果、授权变更、取消竞争与同消息重放。HTTP 对话、预览与确认、回执及双项目同时运行将在 11E–11G 完成。
