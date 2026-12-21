# 分实例 Redis 验收

此目录的 `RedisIsolation.java` 是第 11 步可移植的缓存基础设施核验。需要 Java 21 和两套**隔离测试** Redis，当前支持单口令 `AUTH`。将以下环境变量设置到当前进程，不在命令行参数、仓库或报告中写入密码：

| Mango | 库存 |
|---|---|
| `MANGO_IT_REDIS_HOST` | `INV_IT_REDIS_HOST` |
| `MANGO_IT_REDIS_PORT` | `INV_IT_REDIS_PORT` |
| `MANGO_IT_REDIS_PASSWORD` | `INV_IT_REDIS_PASSWORD` |

在项目根目录执行：

```powershell
New-Item -ItemType Directory -Force .local/acceptance-classes | Out-Null
javac -d .local/acceptance-classes acceptance/RedisIsolation.java
java -cp .local/acceptance-classes RedisIsolation
```

通过时输出 `ownAuth=2 crossAuthDenied=2 sameKeyIndependent=true ttlSeconds=90`。程序向两端写入同名、随机且 90 秒自动过期的合成键；不会扫描或删除业务键。该结果只证明**分实例、不同口令**的拓扑，不能代替真实结果引用的跨项目重放测试，也不能声称共享 Redis 实例的 ACL 已验收。
