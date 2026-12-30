# 内容表工程（Luban）

本目录是**内容表（策划配置）的唯一真相**：Excel 数据 + schema + 导出模板。
产物写到 `game-platform/common_conf/server/`，服务端启动时装载。

> 范围说明：这里只管 **A 层内容表**（物品、掉落、关卡这类随版本走、改完要发版的配置）。
> **B 层运营参数**（开关、概率、上限，需要不发版就改）仍然走 `platform_config.config_param`
> 与 `ConfigParam*` 那一套，不在这里。

---

## 1. 目录结构

```
export/luban/
  luban.conf                 # 分组（c 客户端 / s 服务端）、schema 入口、导出目标
  Defines/item.xml           # 物品 schema：bean 字段 + 表定义 + 字段分组
  Data/item/currency.xlsx    # 基础货币数据（188 行）
  Data/item/stuff.xlsx       # 材料数据（15 行）
  Templates/java-json/       # 自定义 Java 模板（不可变集合等）
```

**Excel 只填数据，schema 在 `Defines/*.xml`**。数据表头固定四行：

| 行 | 第一列 | 其余列 |
|---|---|---|
| 1 | `##var` | 字段名（与 bean 里一致） |
| 2 | `##type` | 类型（`int` / `long` / `string` …） |
| 3 | `##group` | 分组；留空 = 服务端与客户端都要，`c` = 只在客户端产物里出现 |
| 4 | `##` | 中文说明（给人看，工具不读） |
| 5+ | 空 | 数据（从 B 列开始） |

`group` 决定服务端产物里有哪些字段：**服务端不读的展示字段（品质、资源路径、描述…）标 `c`，
导出 `-t server` 时会被裁掉**，不会出现在 `common_conf/server/*.json` 里。

---

## 2. 前置：Luban 与 .NET 运行时

Luban 是**外部工具，不提交进仓库**（.NET 程序，体积与工具链都不属于本工程）。

- 需要 **.NET 8 运行时**（用户级安装即可：`dotnet-install.ps1 -Channel 8.0 -Runtime dotnet`）；
- 需要 Luban v5（发布页的 `Luban.7z`，解压后得到 `Luban/Luban.exe`）。

工具按以下顺序定位 Luban，**不写死磁盘路径**（换机器改本地配置即可）：

1. 命令行 `--luban=<Luban.exe 路径>`；
2. 环境变量 `LUBAN_EXE`；
3. 环境变量 `LUBAN_HOME`（下含 `Luban/Luban.exe` 或 `Luban.exe`）；
4. 仓内本地配置文件 `tools/config-export/luban.properties`（`luban.home` 或 `luban.exe`；
   也可用 `-Dluban.config=<仓库外 properties>` 覆盖配置文件位置；相对路径按配置文件所在目录解析）。

默认配置指向 `tools/config-export/.tools/luban/v5.1.0`（已 gitignore）。首次使用可运行脚本下载并校验：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\setup-luban.ps1
```

脚本默认安装 v5.1.0（与仓库已提交的生成产物一致），校验 SHA256 后解压到 `.tools/luban/v5.1.0/Luban/Luban.exe`；
需要 7z / 7za / 7zr 之一在 PATH 上。换机器时重新跑脚本，或把 `luban.home` 改成机器上的绝对路径，或设置环境变量。

---

## 3. 导出

```powershell
# 在 game-platform/ 目录下执行（先用 JDK 25）
mvn -pl tools/config-export dependency:build-classpath "-Dmdep.outputFile=target/cp.txt"
$deps = Get-Content 'tools\config-export\target\cp.txt' -Raw
java -cp "tools\config-export\target\classes;$deps" com.zyd.game.config.export.LubanExportMain `
     --luban="G:\tools\luban\Luban\Luban.exe" `
     --conf="export\luban\luban.conf" `
     --out="common_conf\server"
```

参数（全部 `--key=value`）：

| 参数 | 默认 | 说明 |
|---|---|---|
| `--luban` | 见上 | Luban 可执行文件 |
| `--conf` | `export/luban/luban.conf` | 工程配置 |
| `--out` | `common_conf/server` | 产物目录 |
| `--code` | 临时目录 | 生成的 Java 代码目录；不给则生成后丢弃（只想要数据时用） |
| `--target` | `server` | Luban 分组目标 |

退出码：`0` 成功 / `1` Luban 校验或导出失败（**旧产物保持不变**）/ `2` 参数或环境错误。

**做法上的一条硬约束**：导出先写到 `<out>.tmp`，全部成功后才整体替换 `<out>`。
直接写目标目录的话，中途失败会留下「一半新一半旧 + 一份新清单」的自相矛盾产物。

---

## 4. 产物与清单

`common_conf/server/` 下有：

```
item_tbcurrency.json     # 188 行
item_tbstuff.json        # 15 行
manifest.jsonl           # 每条：table / file / sha256 / bytes（按表名排序）
```

`manifest.jsonl` 是**发布纪律**，不是 Luban 的产物：它把一批文件绑成「同一次导出」，
服务端启动时逐个比对哈希。三种事故靠它发现：发布包被别的版本覆盖、热更只传了一半文件、
有人手改了产物里的值。

同一份数据两次导出 **逐字节相同**（清单不含时间戳，按表名排序），
所以 `manifest.jsonl` 的 sha256 可以直接当「快照标识」用（日志里打印它的前 12 位）。

---

## 5. 服务端怎么用

```powershell
java ... -Dcom.zyd.game.configDir=<指向 common_conf/server 的绝对路径>
```

- 不配这个 `-D` = 本进程不加载内容表（默认关闭，避免升级即启动失败）；
- 配了就必须成功：目录不存在、清单缺失、哈希不符、缺表、业务规则不过，一律**启动失败**；

**热更 = 换快照**：把导出好的产物目录传给 `ConfigTablesInitial.reload(Path)`，
或直接用管理命令：

```
reload_tables <目录或 zip>            只换内存（重启回退）
reload_tables <目录或 zip> persist    换内存 + 落盘到 -Dcom.zyd.game.configDir
reload_tables check <目录或 zip>      只校验
```

校验全部通过才安装，任何一步失败都保留旧快照 —— 所以运维不需要「逐键改值」，
而是「传一份生成好的配置表」。

---

## 6. 从页面发布到开发环境

`config-studio` 的「发布到开发环境」按钮 = **导出 + 整体替换开发环境目录**：

```powershell
game-platform\tools\config-export\start-config-studio.cmd -PublishDir <开发环境配置目录>
# 或 set CONFIG_STUDIO_PUBLISH_DIR=<开发环境配置目录>
```

- 目标目录来自 `-PublishDir` / 环境变量 `CONFIG_STUDIO_PUBLISH_DIR`（请求里也可 `?target=`）；
- 发布用 staging + 整体替换（失败回滚），不会出现「一半新一半旧」；
- 应答带快照前缀（与游戏服启动日志的 `snapshot=` 对得上）。

---

## 6. 改 schema / 加表

1. 改 `Defines/item.xml`（加 bean 字段或 `<table>`）；
2. 改 Excel 数据（表头四行必须与 bean 对齐）；
3. 重新导出，**带 `--code`** 把生成代码写回 `game-platform/config-tables/src/main/java`：

```powershell
java -cp "..." com.zyd.game.config.export.LubanExportMain `
     --luban="..." --conf="export\luban\luban.conf" --out="common_conf\server" `
     --code="config-tables\src\main\java\com\zyd\game\config\gen"
```

4. 在 `ItemConfigTables`（或对应领域的 provider）里登记新表；
5. `mvn -pl config-tables,mainserver install`，跑用例。

**生成代码禁止手改**（文件头有 auto-generated 标记）。要改行为，改
`Templates/java-json/*.sbn` 后重新导出。
