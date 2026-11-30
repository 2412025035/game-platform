# 导表产物（`platform/common_conf/`）

本目录是 `config-export` 的**输出目录**，服务端读的就是这一份
（`-Dcom.zyd.game.jsonlConfigDir=<本目录>`）。工作簿与描述符在**同级**的
[`../export/`](../export/) —— 2026-11-29 用户定：描述符跟它读的工作簿放在一起，
产物落在 `export/` 的兄弟目录 `common_conf`（与旧工程的 `export/` + `server/common_conf/` 对应）。

| 文件 | 来源 | 行数 | sha256 |
|---|---|---|---|
| `currency.jsonl` | `../export/物品/物品表.xlsx` 的「基础货币」 | 188 | `476ad948213890ea797149033c47b17b6e150c9148cb8f5df55517c00467039b` |
| `stuff.jsonl` | 同一工作簿的「材料」 | 15 | `dcd2fb0e171bcb932cb87c81c62abc32207d35bc7ead045e7a8e3835bec8708b` |
| `manifest.jsonl` | 上面两条的 sha256 与行数（启动时先比对它） | — | — |

**不要手改这里任何文件**：启动时按 `manifest.jsonl` 比对 sha256，改一个字就启动失败
（这是有意的 —— 它拦的是「产物被别的版本覆盖过」这类事故）。

**重新生成**（Excel 改了就重导，两次导出逐字节相同）：

```powershell
java -cp "<config-export 的 classpath>" com.zyd.game.config.export.ConfigExportMain `
     --descriptor=platform\export\物品\item.prop.table.xml --out=platform\common_conf
```

或者用页面：`ConfigStudioMain --root=platform\export`，产物目录按「描述符根的同级
`common_conf`」自动推导。细节见 [`../export/README.md`](../export/README.md)。
