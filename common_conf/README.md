# 导表产物（`game-platform/common_conf/`）

## 1. `server/` —— 当前的服务端产物（Luban）

服务端读的是**这一份**（`-Dcom.zyd.game.configDir=<本目录>/server`）：

| 文件 | 来源 | 行数 |
|---|---|---|
| `server/item_tbcurrency.json` | `game-platform/export/luban/Data/item/currency.xlsx` | 188 |
| `server/item_tbstuff.json` | 同上 `stuff.xlsx` | 15 |
| `server/manifest.jsonl` | 上面两个文件的 sha256 与字节数 | — |

**不要手改**：启动时逐个比对 `manifest.jsonl` 里的哈希，改一个字节就启动失败
（它拦的是「发布包被别的版本覆盖过」「热更只传了一半」「有人手改了产物」这三种事故）。

重新生成（Excel 改了就重导，两次导出逐字节相同）：

```powershell
# 在 game-platform/ 目录下
java -cp "tools\config-export\target\classes;<依赖>" com.zyd.game.config.export.LubanExportMain `
     --luban="<Luban.exe>" --conf="export\luban\luban.conf" --out="common_conf\server"
```

完整说明（Luban 与 .NET 前置、参数、加表流程）见 [`../export/luban/README.md`](../export/luban/README.md)。

**热更**：把导出好的目录传给 `ConfigTablesInitial.reload(Path)` —— 校验全部通过才切换，
失败保留旧快照。运维传的是「一份生成好的配置表」，不是逐个按键改值。

---

## 2. 根目录的 `*.jsonl` —— 旧产物（迁移期保留）

下面这份是**旧的描述符导表路径**的产物，服务端已不再读取它。
保留是为了在迁移完成前能对照与回退；新流程不再产出、也不再修改它们。

| 文件 | 来源 | 行数 | sha256 |
|---|---|---|---|
| `currency.jsonl` | `../export/物品/物品表.xlsx` 的「基础货币」 | 188 | `476ad948213890ea797149033c47b17b6e150c9148cb8f5df55517c00467039b` |
| `stuff.jsonl` | 同一工作簿的「材料」 | 15 | `dcd2fb0e171bcb932cb87c81c62abc32207d35bc7ead045e7a8e3835bec8708b` |
| `manifest.jsonl` | 上面两条的 sha256 与行数 | — | — |

> 注意：根目录的 `manifest.jsonl` 与 `server/manifest.jsonl` 是两个不同格式的清单
> （前者按 `rows`，后者按 `bytes`），不要混用。
