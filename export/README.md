# 导表目录（旧路径：已下线，仅存档数据）

> **已下线（2026-12-08）**：描述符导表路径（`config-schema` + `config-export` 里的 POI 类）
> 已整体删除，`item.prop.table.xml` 也已删除。内容表请走 [`luban/`](luban/README.md)，
> 运营参数请走 [`param/`](param/README.md)。
>
> 本目录**只保留工作簿与登记信息**（`物品表.xlsx` 与下面的产出登记表）：它们是
> 「还有哪些表没迁、id 段怎么分」的事实来源，将来按新设计重新迁移时要用。
> 下面的命令与描述符写法**都已失效**，不要照着执行。

本目录放**工作簿**（`*.xlsx`）与**表描述符**（`*.table.xml`）：读哪个工作簿、哪个 Sheet、
从第几行开始是数据、有哪些字段、什么类型。Excel 只填数据，类型与默认值一律在这里声明 ——
理由见 [`docs/reference/config-strategy/editing.md`](docs/reference/config-strategy/editing.md) §4.2 / §4.4。

**布局（2026-11-29 用户定）**：描述符与它读的工作簿放在同一个目录（`export/物品/`），
产物落在**与 `export/` 同级**的 `game-platform/common_conf/` —— 与旧工程的
`export/` + `server/common_conf/` 一一对应。这样换台机器不用改路径，
也不会出现「描述符指到 `game-platform/` 外面」的情况。

**描述符是写侧的**：`config-export` 用它校验并导出 `.jsonl`。
读侧**不读描述符**（`config-schema` 在那里只提供 `ConfigProblem` 这个问题的形状），
字段名写在消费方的 `fromJson` 里 —— 两侧对齐靠「产物本身就是契约」：
导出侧改了字段名而读侧没改，产物里就没有那个键，`fromJson` 立刻报「缺少字段」。
理由见 `archive/module-docs/reference/config-strategy-history-2026-12-29.md` §14.4。

---

## 1. 登记表（工作簿 → 产物）

产物规范第 10 条要求「产物名与登记表一致」（`docs/reference/config-strategy/artifact-format.md` §12.1.1），
所以**新增产物必须先在这里登记**，再写描述符。

现状（2026-11-26）：`基础货币` 与 `材料` 已完成迁移（同一个描述符 `item.prop.table.xml`，
真实工作簿实测通过）。其余 11 个产物的产物名与主键沿用旧描述符
（`export/物品/物品表.xml` 的 `output=` 与 `id="${…}"`），但它们**还没有描述符**，
仍由旧工具产出 XML。

> **2026-11-26 用户定：暂停按这个旧工作簿继续迁表。**
> 旧工作簿里有几张表不是新工程真正想要的（列与语义都带着旧客户端/旧玩法的痕迹），
> 继续机械迁移等于把旧设计搬进来。本表**只作现状记录**（哪几张已迁、哪几张被数据挡住），
> 不要按它推进。以后要加的表按新工程的需要重新设计，再用同一套工具链接。

| 工作簿 | Sheet | 产物（`<表名>.jsonl`） | 主键列 | id 段 / 键说明 | owner | 父键 | 状态 |
|---|---|---|---|---|---|---|---|
| `export/物品/物品表.xlsx` | 基础货币 | `currency` | 编号 | `11_xx_xxx`（实测 1101001 起） | 待填 | — | ✅ 已迁移（188 行） |
| 同上 | 道具 | `prop` | 编号 | `12_xx_xxx` | 待填 | — | ⬜ 未迁移 |
| 同上 | 材料 | `stuff` | 编号 | `25_xx_xxx`（实测 2500000 起） | 待填 | — | ✅ 已迁移（15 行） |
| 同上 | 碎片 | `piece` | 编号 | `14_xx_xxx` | 待填 | — | ⛔ 被数据挡住（见下） |
| 同上 | 挂机物品 | `hangUpMaterial` | 编号 | 待填 | 待填 | — | ⬜ 未迁移 |
| 同上 | 时效物品 | `periodMaterial` | 编号 | 待填 | 待填 | — | ⬜ 未迁移 |
| 同上 | 时效重置物品 | `period_clear_material` | 编号 | 待填 | 待填 | — | ⬜ 未迁移 |
| 同上 | 限时道具 | `limited_time_prop` | 编号 | 待填 | 待填 | — | ⬜ 未迁移 |
| 同上 | 特殊物品 | `specialThing` | 编号 | 待填 | 待填 | — | ⬜ 未迁移 |
| 同上 | 自动恢复 | `autoRecover` | 编号 | 待填 | 待填 | — | ⬜ 未迁移 |
| 同上 | 道具转化规则 | `conversion` | id | 待填 | 待填 | 道具 → `prop.编号`（待确认） | ⬜ 未迁移 |
| 同上 | 物品条件方案 | `material_condition_scheme` | 方案编号 | 待填 | 待填 | 道具 → `prop.编号`（待确认） | ⬜ 未迁移 |
| 同上 | 键值配置 | `kv_config` | key | 字符串键 | 待填 | — | ⬜ 未迁移 |

**`碎片` 为什么迁不了（2026-11-26 实测）**：这张表 39 列，其中第 20~22 列**没有表头却有数据**
（第 20 列 1 个「勿用」、第 21 列 39 个装备名、第 22 列 39 个数字）。按列名定位的绑定器
无法声明没有表头的列，而「表里有数据但没声明」是 ERROR（那正是「悄悄丢一列数据」的形态）。
**处置在数据侧**：确认这三列是废弃列后删掉，再迁；不要为了迁它去放宽这条守卫。

`道具使用说明` 与 `获取途径` 是纯文档 Sheet，**不产出任何东西**，不需要登记
（工具会把它们列进「跳过（没有声明）」）。

迁移顺序（一次一张，每张都能独立验证）：`currency` → `stuff`（已完成）→ 其余小表 →
`prop`（43 列、1460 行，最复杂）。

## 2. 描述符放在哪、叫什么

```
export/
  物品/
    物品表.xlsx            ← 工作簿（唯一真相）
    item.prop.table.xml    ← 工作簿级描述符：基础货币 → currency，材料 → stuff
  武将/                    ← 待建（按 owner 拆，见 docs/reference/config-strategy/editing.md §5.2）
common_conf/               ← 产物（currency.jsonl / stuff.jsonl / manifest.jsonl）
```

- 目录 = **owner 模块**（`物品` / `武将` / `战斗` …），不是「一个工作簿一个目录」；
- 工作簿与它的描述符**同目录**：描述符里的 `workbook` 只写文件名（`物品表.xlsx`），
  不写 `../` 或绝对路径 —— 它相对本文件所在目录解析；
- 产物目录固定为**描述符根的同级 `common_conf`**（`export/` 的兄弟目录），由工具推导、不用填；
- 文件名 = **工作簿标识** + `.table.xml`（`Table/@name` 与它一致，例如 `item.prop`）；
  一个描述符里的每个 `<Sheet>` 用自己的 `@table` 指定**产物名**（`currency` / `stuff`）；
- **一个工作簿一个描述符**：清单（`manifest.jsonl`）是「一次导出」的产物，把同一个工作簿
  拆成两个描述符会让两次导出互相覆盖清单。

## 3. 怎么跑（写侧）

**推荐：用 config-studio（本地页面，2026-11-27）**

```powershell
# 在仓库任意位置执行。脚本自己找 JDK 25+ 与 Maven，首次会构建 config-schema + config-export
game-platform\tools\config-export\start-config-studio.cmd
# 浏览器打开 http://127.0.0.1:8765/ → 选择目录 → 勾选工作簿 → 校验 / 导出
```

**不想装 Maven**：用发行包 —— `mvn -pl tools/config-export -am package` 产出
`tools/config-export/target/config-export-1.0.0-deploy.zip`，解压后双击 `bin\start-config-studio.cmd`
（依赖已在 `lib\*.jar` 里，只需要 JDK 25+）。

常用参数（都可省略）：`-Port 9000`、`-Root <描述符目录>`、`-NoBrowser`、
`-SkipBuild`（不构建，直接用上次的 `target\classes`）、`-WithTests`（构建时跑用例）。

**页面会记住最近用过的目录**：下拉框里直接选，不用每次重选；最近用的排最前，最多 10 个，
「移除」按钮可以删掉。记忆存在 `~/.config-studio/roots.json`（用户目录，不进仓库），
换浏览器、清缓存、`mvn clean` 都不丢；位置可用 `--state=<文件>` 改。

脚本等价于下面这条命令（手动跑时用得到；classpath 用
`mvn -pl tools/config-export dependency:build-classpath -Dmdep.outputFile=target\studio-cp.txt` 生成）：

```powershell
java -cp "<config-export 的 classpath>" com.zyd.game.config.export.ConfigStudioMain --port=8765 --root=game-platform\export
```

- **描述符目录在页面里点选**（服务端目录浏览），不用手填路径；
- **产物目录不用选**：按规则自动落在**描述符根的同级 `common_conf`**
  （`--root=game-platform\export` → `game-platform/common_conf`）。
  服务端只读一个目录（`-Dcom.zyd.game.jsonlConfigDir`），所以产物必须集中，不能按 owner 分散；
- 产物**要提交**（与旧工程的 `server/common_conf/` 一致）：服务端读的就是这一份。
  「Excel 是唯一真相」仍然成立 —— 产物是它的确定性输出，重导一次 sha256 不变；
- 一个 xlsx 一个导出单元；可以一次勾选多个工作簿，清单会合成**一份**。

**改界面时**（前端源码在 `frontend/`；产物由 Maven 构建期生成，不进仓库）：

```powershell
cd game-platform\tools\config-export\frontend
npm install      # 首次（本地开发/IDE 用）
npm run dev      # 本地开发

# 正式产物：直接跑 Maven 构建（generate-resources 阶段自动执行 npm install + npm run build）
cd game-platform
mvn -pl tools/config-export clean install
```

**命令行（CI / 脚本）**

```powershell
# 校验 + 导出到目录（通过才有产物；有 ERROR 时不留任何文件）
java -cp "<config-export 的 classpath>" com.zyd.game.config.export.ConfigExportMain `
     --descriptor=game-platform\export\物品\item.prop.table.xml `
     --out=game-platform\common_conf

# 只看某个 Sheet 的前 20 行（不导出）
java -cp "<同上>" com.zyd.game.config.export.ConfigExportMain `
     --descriptor=game-platform\export\物品\item.prop.table.xml `
     --preview=基础货币
```

`workbook` 属性**相对描述符所在目录**解析（`ConfigChecker.check` 的约定），
工作簿与描述符同目录，所以 `game-platform/export/物品/item.prop.table.xml` 里只写 `物品表.xlsx`。
不要写绝对路径 —— 换一台机器就失效。

退出码：`0` 通过 / `1` 有问题 / `2` 参数或读取失败（CI 按退出码判断）。

**运营参数（不进产物，进库）**

运营参数（活动开关、消耗、概率这类「随时要改、又不能发版」的键）**不产出 `.jsonl`**：
它们落在 `platform_config`.`config_param`，由导出侧生成增量 SQL。口径见
`docs/reference/config-strategy/ops-params.md` §9 与 `docs/reference/config-strategy/export-sql.md` §10，表结构见 `docs/reference/database/platform-config.md` §4.6e。

```powershell
java -cp "<config-export 的 classpath>" com.zyd.game.config.export.ParamPublishMain `
     --env=dev --version=12 `
     --current=<本次参数快照 params.jsonl> `
     --previous=<上一次导出的快照>              # 可选：缺 = 全部算新增
     --overrides=<GM 覆盖快照 overrides.jsonl>   # 可选：缺 = 按「没有任何覆盖」处理
     --out=out\param-publish.sql
```

三条边界（`ParamPublishPlannerTest` / `ParamPublishMainTest` 共 16 条用例守着）：
**只写 `config_param`**（不碰 GM 独占的 `config_override`）、**只输出变化行**、
**被 GM 覆盖遮蔽的键必须报告**（否则「导了库怎么没生效」必然发生一次）。

注意生成的脚本**不含 `USE`**，部署时用 `mysql --database=platform_config < ...` 指定库。
**目前 `config_param` 还没有读者**（读取侧 `override ?? base` 合并未做），
所以「SQL 执行成功」不等于「参数生效了」。

## 4. 怎么跑（读侧）

**原则：校验在读取时做，只校验业务需要的。** 描述符是**写侧**的（校验 Excel 用），
读侧不读它 —— 字段名写在消费方的 `fromJson` 里，读什么就校验什么。
类型 / 必填 / 枚举 / 未声明键由写侧负责；产物被手改过用 `manifest.jsonl` 的 sha256 比对发现。

```java
JsonlTable<Currency> CURRENCY = new JsonlTable<>() {
    public String tableName() { return "currency"; }

    public Currency fromJson(JsonObject row) {
        // 读什么就校验什么：缺字段 / 不是整数 / 枚举映射不上 → 抛 ConfigRowException，
        // 读取器会补上行号，并在遍历完所有行后一次报全。
        // 注意：getAsLong() 对 "1.5" 会截断成 1 —— 判「是不是整数」要判字符串。
        // 完整的取值助手与规则见 mainserver 的 CurrencyTable（本仓库的第一个真实实现）。
        long id = Long.parseLong(text(row, "id", "编号"));
        if (id <= 0) throw new ConfigRowException("编号", Long.toString(id), "必须是正整数");
        return new Currency(id, text(row, "name", "名字"));
    }

    public String keyOf(Currency row) { return Long.toString(row.id()); }
};

JsonlManifest.verify(configDir, "currency");                       // 先确认产物没被改过
LoadedTable<Currency> loaded = JsonlReader.read(
        configDir.resolve("currency.jsonl"), CURRENCY);
Currency c = loaded.get("1101001");
```

业务不变量（孤儿行、`useType=None` 却填了参数、变长集合为空）只能由消费方判 ——
它们随业务变化，**不进 `config-schema`**（`docs/reference/config-strategy/validation.md` §8.2 第 7~12 条）。

跨表规则的骨架在 `mainserver` 的 `ConfigCrossTableChecks`（读完未安装时跑，失败则一张表都不装）。
**当前只有一条**「同一 `ItemType` 下定义 id 不重叠」；孤儿行那几条要等 `prop` / `conversion`
迁进来 —— 缺的是表，不是代码（`Rule` 接口已经就位，加规则不用改调用方）。

**已经这么接的第一个消费方**：`mainserver` 的 `com.zyd.game.gameserver.config.jsonl`
（`CurrencyTable` / `CurrencyCatalog` / `JsonlConfigInitial`，`-Dcom.zyd.game.jsonlConfigDir`，
默认关闭）。失败语义：抛 `ConfigLoadException`（带全部 `ConfigProblem`）= **启动失败**，
不允许「跳过坏行继续跑」。

**已装载的表可以直接接成 `ItemCatalog`**：`mainserver` 的 `JsonlItemCatalog` 把
`currency` / `stuff` 映射成 `ItemDefine`（货币的「物品上限」→ 持有上限，0 = 不限；
材料没有持有上限列 → 不限），`UserItemService` 的发放/扣减上限校验就来自这里。
映射只覆盖已确认的语义，不拿「单格堆叠上限」取代「持有上限」。

## 5. 实测基线（2026-11-26）

`game-platform/export/物品/item.prop.table.xml` + `game-platform/export/物品/物品表.xlsx`（2026-11-26）：

```
基础货币：190 行 × 16 列，声明 16 个字段 → 0 错 1 警告（63 个公式单元格汇总成一条）
材料：  17 行 × 17 列，声明 11 个有数据的列 → 0 错 1 警告（12 个公式单元格）

currency.jsonl  188 行  sha256=476ad948213890ea797149033c47b17b6e150c9148cb8f5df55517c00467039b
stuff.jsonl      15 行  sha256=dcd2fb0e171bcb932cb87c81c62abc32207d35bc7ead045e7a8e3835bec8708b
manifest.jsonl         （两条记录：currency + stuff）
```

两次导出这些值完全相同（确定性）。改描述符的字段名 / 顺序、或改 Excel 的数据，
都会改对应产物的 sha256 —— 所以它们是**回归基线**：重构后重跑，sha256 不变就说明产物没变。

**2026-11-29 随目录搬迁复跑（实测）**：工作簿与描述符一起搬到 `game-platform/export/物品/`、
产物写到 `game-platform/common_conf/` 之后重跑
（`ConfigExportMain --descriptor=game-platform\export\物品\item.prop.table.xml --out=game-platform\common_conf`，
JDK 25.0.4.1）：`currency.jsonl` 188 行 / sha256 `476ad948…39b`、`stuff.jsonl` 15 行 /
sha256 `dcd2fb0e…08b`，**与 2026-11-26 的基线逐字节相同** —— 搬迁没有改变产物。

**`currency.jsonl` 的 sha256 从「只有 currency 一个 Sheet 的描述符」时代起就没变过**
（476ad948…）—— 把描述符改成工作簿级、加上第二个 Sheet，不影响已有产物的字节。
