# 运营参数表（B 层）

本目录放**运营参数**的工作簿：活动开关、概率、上限、消耗这类「不改代码、不重发版本也要能改」的键。
它们最终进数据库 `platform_config.config_param`，不是内容表产物。

## 为什么和 `luban/` 分开

| | 内容表（`export/luban/`） | 运营参数（本目录） |
|---|---|---|
| 谁改 | 策划，随版本走 | 运营，随时改 |
| 载体 | 文件（随包发布），启动加载 | 数据库，周期刷新 |
| 生效 | 重启（或热更换快照） | 不发版、最多一个刷新周期 |
| 形态 | 强类型表（行 = 对象） | key-value |

所以它不走 Luban（Luban 产出强类型行），而是「Excel → 快照 → 增量 SQL」。

## 工作簿格式

`运营参数表.xlsx`，表头在第 1 行，按**中文列名**定位：

| 表 | 键 | 值 | 说明（可选） |
|---|---|---|---|
| `activity` | `openCost` | `200` | 活动开启消耗 |
| `activity` | `open` | `1` | 1 开 / 0 关 |
| `item` | `flushIntervalMs` | `1200` | 物品刷库间隔（毫秒） |

- 「表」= 逻辑表名（与 `config_param.TableName` 一致，只允许字母数字与 `_ .`）；
- 「键」= 参数键（表内唯一，只允许字母数字与 `_ . : -`）；
- 「值」= **字符串原样入库**：存储层不猜类型（`200` 还是 `200 秒` 由读取方解释）。

## 导出

```powershell
java -cp "tools\config-export\target\classes;<依赖>" com.zyd.game.config.export.ParamSnapshotMain `
     --xlsx="export\param\运营参数表.xlsx" --out="export\param\params.jsonl"
```

- 产物按 `(表, 键)` 升序，**两次导出逐字节相同**；
- 重复键 / 空表名 / 空键 / 缺列 → 报错并带 **Excel 行号**；
- `--check` 只校验，不写文件。

## 发布

见 `docs/reference/user-guide/config-game.md` §3.5a：`ParamPublishMain` 把快照变成只写 `config_param` 的增量 SQL。
单个值的热改走 GM 的运营参数页面（写 `config_override`）。

**一键发布（2026-12-09；2026-12-10 改成整表替换）**：GM 也可以直接读这份 `params.jsonl` 发布 ——
`POST /api/gm/config-params/publish`（`file` 上传，或 `path` 读线上环境里已放好的文件）。
语义与 `ParamPublishMain` 相同（只写 `config_param`、只写变化行），区别是它会在同一个事务里
写 `config_param_publish`（谁、从哪个文件、哪一批）并逐台通知游戏服立刻重读。
**默认整表替换**（`prune=true`）：文件里没有的键会被删掉（下线活动、废弃开关就该消失），
只传单表时传 `prune=false`。默认 dry-run，先看差量再发。详见 `docs/reference/user-guide/tasks-gm-web.md` §4.3。

**覆盖没有到期时刻（2026-12-10）**：GM 的覆盖（`config_override`）**长期生效**，只有显式撤销才结束。
所以 `overrides.jsonl` 里不再需要 `expireAtMs`（老文件带着这个字段会被忽略），
遮蔽报告里改用「原因」而不是「到期时间」说明该找谁撤销。
