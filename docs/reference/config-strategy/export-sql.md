# 配置方案 §10：导出落库（生成增量 SQL，不直连）

> **来源（2026-12-29 重组）**：原 `docs/reference/config-strategy.md` §10，正文原样迁移，小节号沿用。
> 入口与决策总表见 `docs/reference/config-strategy.md`；表结构与建库见 `docs/reference/database-schema.md`。

## 10. 导出落库：生成增量 SQL，不直连

- **SQL 本身就是评审物**：可 diff、可 review、可回滚；
- 工具不需要生产库凭据；
- 只生成**变化行**（对比上一次产物或库里的 `Version`）；
- 部署工具**可以用事务**——它不是游戏服，`口径 1`（游戏服不开事务）不适用，
  但这段逻辑不要进 `mainserver`；
- 写完后跑一次校验 SQL（行数 + 内容摘要）与产物 hash 对齐，才算完成。

**已实现（2026-11-27）：运营参数的 base 写入**（`config-export` 的 `ParamPublish*`）

```powershell
java -cp tools/config-export/target/classes;<gson jar> com.zyd.game.config.export.ParamPublishMain `
  --env=dev --version=12 `
  --current=<本次参数快照 params.jsonl> `
  --previous=<上一次导出的快照>        # 可选；缺 = 全部算新增
  --overrides=<GM 覆盖快照 overrides.jsonl>  # 可选；缺 = 按「没有任何覆盖」处理
  --out=<out/param-publish.sql> --now=<epoch 毫秒> --zone=Asia/Shanghai
```

三条边界（用例 `ParamPublishPlannerTest` 11 条 + `ParamPublishMainTest` 5 条守着）：

1. **只写 `config_param`**：生成器里没有任何一条路径产出 `config_override` 的写语句。
   断言方式不是「看着像」，而是逐行扫生成的 SQL（注释行除外）里不许出现这张表名。
2. **只输出变化行**：与 `--previous` 逐键比较，值相同不写。整批重写会让每次发布都改掉所有行的
   `UpdatedAtMs`，之后没人能从这张表看出「这次改了什么」。
3. **遮蔽必须报告**：本次改动的键若正被 GM 覆盖，新 base 写进去也**不会立刻生效**，
   报告里要出现 `表.键  base=旧 → 新  被 override 遮蔽（操作员，override=值，原因是 …）`，
   同一段也写进 SQL 的注释（评审时才看得到）。覆盖**没有到期时刻**（2026-12-10 起），
   所以报告里用「原因」代替原来的「到期」，让人知道该找谁撤销。

**为什么参数快照是文件而不是连库**：导出工具不持有生产库凭据。上一次 base 与当前 GM 覆盖
各由一处产出，交给本工具读；没有 `--overrides` 时报告会**显式写出这个前提** ——
静默假定「没有覆盖」会让遮蔽报告永远是空的。

**实测（2026-11-27，本机 MySQL 5.7.44）**：用 3 条参数（其中 1 条与上次相同、1 条被覆盖）
生成 SQL → 报告 `变化 2 条（新增 1 / 修改 1），未变 1 条` + 1 条遮蔽行 →
`mysql --database=platform_config < param-publish.sql` 退出码 0，`config_param` 恰好 2 行、
`config_override` 仍是 0 行、值 `别'删'库` 原样入库；**同一脚本再跑一遍仍是 2 行**（upsert 幂等）。
注意生成的脚本**不含 `USE`**：它不该决定连哪个库，部署时用 `--database=` 指定。

**仍未实现**：其它键还没有业务读它（`item.flushIntervalMs` 是第一个，见下）。

**第一个真正被业务读的键（2026-11-29）：`item.flushIntervalMs`**

刷库节奏已抽成通用抽象 `misc.writebehind`（`FlushTarget` / `FlushRegistry` / `FlushPolicy` /
`FlushSpill`）：**固定 200ms 节拍** + 每个模块自己的间隔 `<模块>.flushIntervalMs`。
物品是第一个用户（`ItemFlushTarget`，间隔 1000 / 200~10000 毫秒）。

| 项 | 值 / 做法 | 为什么 |
|---|---|---|
| 默认 | 1000 毫秒 | 与引入参数之前完全一致（不配参数的部署行为不变） |
| 允许 | 200~10000 毫秒，越界**夹住** + WARN | 上限是「崩溃丢多久」的兜底：配成 1 小时等于关掉持久性，而页面只显示一个数字 |
| 生效 | 调度器固定 200ms 节拍，每轮读快照判断该不该刷 | 把间隔写进 `Schedulor.register(period)` 的话，改值就得「取消 + 重新注册」——那是有状态动作（漏取消就是两个任务同时在刷） |
| 坏值 | **降级成默认值 + 一条 WARN**（同一坏值只记一次），不抛 | 见下 |
| 节拍约束 | `TICK_MS <= minIntervalMs`，`register` 当场拒绝 | 否则配到下限时实际间隔被节拍抬上去，「最小值」变成空话 |
| 关服 | 8 秒预算内重试排空 → 仍失败则落盘 `item-flush-spill.jsonl` → 下次启动补写 | 「关服必须刷进库」在库不可用时靠重试做不到，落盘是最后一道保险 |

**为什么这里「坏值不抛」**：这个读发生在周期任务里。抛出去 → 这一轮刷库被跳过 →
条目留在缓存 → 连续抛就是**永不刷库**（内存涨、崩溃丢全部）。丢的是玩家资产，不是一条配置，
所以降级。这与 `GameParams` 的「类型不对就抛」不矛盾：那条口径针对一次性决策。

**用例**：`misc` 的 `FlushPolicyTest`（6）/ `FlushRegistryTest`（12）/ `FlushSpillTest`（7），
`mainserver` 的 `ItemFlushTargetTest`（7）。1:1 敏感性验证：关服排空去掉重试 →
`drainRetriesUntilItSucceeds` 红；有未知模块时也删文件 → `replayKeepsFileWhenAModuleIsUnknown` 红。

**游戏服侧已接（2026-11-27）**：`mainserver` 的 `com.zyd.game.gameserver.config`

| 类型 | 作用 |
|---|---|
| `GameParamDb` | 连接配置（`-Dcom.zyd.game.params.dbProperties`，**默认不启用**）；键 `url` / `user` / `password` / `env` / `driver`，`env` 必填 |
| `GameParams` | 不可变快照 + 类型化取值（`intValue` / `longValue` / `boolValue` / `text`） |
| `GameParamCache` | 启动加载 + 30 秒周期刷新 + **失败保留旧快照** + 状态串 |

挂进 `ConfigCaches`：`reload_config` 与 `print_info` 的应答里多了
`params[env=… keys=N rounds=… failures=…]`（没启用时是 `params[disabled]`）。

三条取值口径（都有用例，且都做过 1:1 敏感性验证）：

1. **键不存在 → 用调用方给的默认值**：所以不配参数时行为与加参数之前完全一致（升级不会因为少配一个键而变）；
2. **键存在但类型不对 → 抛**（消息带 `表.键=实际值`）：静默退回默认值会让「配了没生效」变成猜谜；
3. **快照里是合并后的生效值**（`override ?? base`），所以 GM 一改、下一轮刷新就生效。

**实测（2026-11-27，真库探针）**：`url` 指向 `platform_config`、`env=dev`，
库里两条 base（`openCost=200`、`enabled=true`）→
`status=env=dev keys=2 rounds=1 failures=0`、`openCost=200`、`enabled=true`、缺失键走默认值 `42`；
再插一条 GM 覆盖（`openCost=180`）后重跑 → **`openCost=180`**（`override ?? base` 在游戏服侧生效）。

**踩到的一条**：`GameParamDb.dataSource()` 必须**显式 `Class.forName(driver)`** ——
`DriverManagerDataSource` 自己不加载驱动，不加载的报错是
`No suitable driver found for jdbc:mysql://…`，那句话指不到类名，而运维的第一反应会是「库没起来」。

**GM 侧已实现（2026-11-27）**：`game-platform/gm` 的 `com.zyd.game.gm.configparam`

| 接口 | 角色 | 作用 |
|---|---|---|
| `GET /api/gm/config-params?table=` | `GM_VIEWER` | base → 覆盖 → 谁/为什么/何时到期 |
| `PUT /api/gm/config-params/{table}/{key}` | `GM_OPERATOR` | 设覆盖（值 / 原因 / 到期时刻） |
| `DELETE /api/gm/config-params/{table}/{key}` | `GM_OPERATOR` | 撤销（置 `IsActive=0`，不删行） |

四条规则：写要过 `gm.params.hotfix-keys` 白名单（否则 403 + 允许清单）；
撤销**不看**白名单（撤销只会回到 base，键被移出白名单后禁止撤销等于让旧覆盖永远生效）；
到期时刻可缺省 24 小时、上限 30 天（越界 400）；撤销不删行。
**默认关闭**（`gm.params.enabled=false`，关着时接口 404）。
写侧实现在 `misc.configparam.publish`（`ConfigParamOverrideWriter`：「先撤销旧的、再插新的」
在一个事务里 —— 分开执行时中间崩溃会让该键静默回到 base，而页面已回「已保存」）。

真库实测（2026-11-27，`misc` 的 `JdbcConfigParamOverrideWriterTest` 7 条）：
第二次写同一键 → 旧行 `IsActive=0`、新行 `IsActive=1`、**历史两行都在**；撤销后行仍在只是 `IsActive=0`；
别的环境（`prod`）的行不受影响。1:1 敏感性：去掉「先撤销旧的」→ 只有
`secondOverrideRevokesTheOldOneAndKeepsHistory` 与 `otherEnvironmentsAreUntouched` 红。

**读取侧已实现（2026-11-27）**：`misc` 的 `com.zyd.game.misc.configparam`

| 类型 | 作用 |
|---|---|
| `ConfigParamStore` | 只读接口：`all()`（唯一原始方法）、`value(表, 键)`、`table(表)` |
| `JdbcConfigParamStore` | 两条查询 + 合并；构造时绑定**一个环境**（没有「读所有环境」的入口） |
| `ConfigParamMerger` | 纯函数：`override ?? base`，四条规则见类注释 |
| `ConfigParamBase` / `ConfigParamOverride` / `ConfigParamValue` | 值对象；`ConfigParamValue` 同时带 base 与覆盖，供 GM 页面显示「base → 覆盖 → 谁/为什么/何时到期」 |

四条规则（`ConfigParamMergerTest` 7 条 + `JdbcConfigParamStoreTest` 9 条，真库实测全绿）：

1. **覆盖优先**；
2. **到期即失效**：判据 `ExpireAtMs > now`，**不看** `IsActive` —— 清理任务可能没跑，
   按 `IsActive` 判定会把过期覆盖当成生效；
3. **只有覆盖、没有 base 的键也保留**（`baseValue` 为 `null`）：GM 可以先给「导出还不知道」的键设覆盖，
   丢掉它会让 GM 的动作静默无效；
4. **同一键两条生效覆盖直接抛**：MySQL 5.7 没有部分索引，这条只能靠代码守。

两次 1:1 敏感性验证：SQL 去掉 `IsActive = 1` → 只有 `revokedOverrideIsIgnored` 红；
合并去掉到期过滤 → 只有 `expiredOverrideIsIgnored` 红。

**已知边界**：两条查询不在一个事务里（并发的一次 GM 覆盖可能落在两次查询之间，只影响
「这一瞬间哪个生效」）；**不做缓存**（失效条件有两类：导出批次变了、覆盖到期了，放在本层会让
「谁负责刷新」变成两个答案）；**目前没有任何真实消费方** —— 游戏服与 GM 都还没接。
