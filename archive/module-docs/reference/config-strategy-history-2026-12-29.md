# 配置方案：历史版本说明与旧描述符/JSONL 实现记录（2026-11-25 ～ 2026-12-08）

> **归档说明（2026-12-29）**：从 `docs/reference/config-strategy.md` 迁出的历史版本说明与原 §13–§15；只读历史，不作现行口径。现行配置方案见原文档头部、`export/luban/README.md`、`export/param/README.md`。

## 历史版本说明（原文）

> 最后更新：2026-11-25（第二版：确定 JSONL、重排优先级为「书写易 > 读取易 > 落库易」、校验分两档、补实现设计）
>
> 这份文件回答**为什么这样分、改哪个维度会影响什么**。表结构与字段清单不写在这里
> （见 `export/README.md` 的登记表与各表 schema 声明），建库 SQL 在 `game-platform/db/schema/`。
> 规则出处：`.github/copilot-instructions.md` §三（工具优先 Java）、§八（数据库与初始化）。
>
> **外部 `server/`（pjc5）与仓库根的 `export/`（旧导表工具与 476 个描述符）只作参考。**
> 它们**不是兼容目标，也不是设计约束**：不为了迁就老 XML 消费方而保留 XML，
> 不为了复用旧描述符而沿用 `${列名}` 模板。唯一仍然使用的，是它们作为
> 「中文列名 → 英文字段名」的现成映射来源（§4.3）。
>
> **自有目录是 `game-platform/export/`（工作簿 + 描述符）与 `game-platform/common_conf/`（产物）** ——
> 2026-11-29 用户定：描述符跟它读的工作簿放在一起，产物落在 `export/` 的同级 `common_conf`。

> **2026-12-07 变更（A 层导表内核已切换，读前先看这条）**：
> 内容表（A 层）的导出工具换成 **Luban**，工程在 `game-platform/export/luban/`，
> 产物在 `game-platform/common_conf/server/`（`item_tb*.json` + `manifest.jsonl`），
> 服务端通过 `-Dcom.zyd.game.configDir` 装载（`ConfigTablesInitial`，两阶段 + 哈希校验 +
> `reload(Path)` 热更换快照）。生成代码在 `game-platform/config-tables`。
> 本文档里「描述符（`*.table.xml`）+ JSONL」的**决策与理由仍然成立**（三层分法、
> 校验分档、确定性产物、清单防篡改），只是**写侧实现**由自研描述符路径换成了 Luban；
> **旧的描述符路径与 `config-schema` 已于 2026-12-08 整体删除**，新增表只走 Luban（见 `export/luban/README.md`）。
> B 层运营参数（§9/§10）**未变**，并且已补上上游：`ParamSnapshotMain` 把运营参数表导成 `params.jsonl`。

## 13. 实现状态

> **2026-12-08 更新**：下表的「JSONL + 描述符」实现已被 Luban 取代，**且旧路径已整体删除**。
> 已删除：`config-schema` 模块、`config-export` 的描述符/JSONL 导出类（`ConfigStudioService` /
> `XlsxSheetSource` / `ConfigExporter` 等）、`misc.config.jsonl` 包、`mainserver` 的 `config.jsonl` 包
> 与 `CurrencyTable` / `StuffTable` / `ItemJsonlTables`。
> 现在实际生效的是：`game-platform/config-tables`（生成代码 + 清单校验 + 快照 + `ConfigProblem`）、
> `mainserver` 的 `config.tables`（装载 + 热更 + 业务规则）、`export/luban/`（Luban 工程与产物）、
> `export/param/`（运营参数表 → `params.jsonl`）。下表保留作迁移前记录。

| 组件 | 状态 |
|---|---|
| `config-schema`（契约模块，零依赖） | **已建**：`ConfigProblem`（含 `Severity`）/ `FieldSpec` / `SheetSchema` / `SheetDescriptor` / `TableDescriptor` / `DescriptorParser` / `TypeText`；**8 条用例**（含文法往返等价） |
| `config-export`（写侧） | **已建**：`SheetDescriptor` / `TableDescriptor` / `DescriptorParser` / `SchemaBinder` / `Columns` / `SheetGrid` / `Row` / `SheetValidator` / `CrossSheetValidator` / `SheetSource` / `XlsxSheetSource` / `MergedRegion` / `SheetPreview` / `ConfigChecker` / `JsonlWriter` / `ManifestWriter` / `ConfigExporter` / `ConfigExportMain`；**77 条用例** |
| Excel 读取（`XlsxSheetSource`） | **已建**（POI 6.0.1，2026-12-25 由 5.4.1 升级）：整数/小数/日期/布尔/空串 vs 空格子/公式/合并单元格都有用例；POI 6 的 `DataFormatter` 公式默认行为已在 `ParamSnapshotMain` 显式保持旧行为 |
| 产物写出（`JsonlWriter` / `ManifestWriter` / `ConfigExporter`） | **已建**：12 条产物规范逐条有用例；确定性（两次导出字节相同）已验证 |
| `misc` 的 JSONL 读取（目标形状） | **已建（2026-11-26）**：`JsonlTable`（读取契约 + `keyOf`）/ `JsonlReader`（读取 + 业务校验同一趟、一次报全）/ `LoadedTable`（行 + 主键索引）/ `ConfigRowException`（带列名与实际值）/ `ConfigLoadException` / `JsonlManifest`（sha256 完整性）；**18 条用例**（`JsonlReaderTest` 10 + `JsonlManifestTest` 8） |
| 前两张表（`mainserver` 接 `currency` + `stuff`） | **已建（2026-11-26；2026-11-30 按物品类型分包）**：物品模块 `com.zyd.game.gameserver.module.item` 下，`currency` 包放 `CurrencyConfig` / `CurrencyTable` / `CurrencyCatalog` / `CurrencyItemSource`，`stuff` 包放同类内容；通用机制（`JsonRowValues` / `TableHolder` / `JsonlConfigInitial` / `JsonlCrossTableChecks` / `JsonlTableProvider`）在 `com.zyd.game.gameserver.config.jsonl`。启动链一步（`-Dcom.zyd.game.jsonlConfigDir`，默认关闭；两阶段装载）；**30 条用例**（`CurrencyTableTest` 13 + `StuffTableTest` 8 + `JsonlConfigInitialTest` 9）；真实产物端到端已验证 |
| 物品定义桥（`module.item.JsonlItemCatalog`） | **已建（2026-11-26；2026-11-30 移到 `module.item`）**：把上面两张表接成 `misc.item.ItemCatalog`，`UserItemService` 直接可用。只映射已确认语义：货币的「物品上限」→ `maxAmount`（0 = 不限），材料**没有**持有上限列 → `maxAmount=0`（**不拿单格堆叠上限取代**）；类型之间不串；查不到返回空、配置没装载抛；**9 条用例** |
| 物品写服务装配（`UserItemRuntime`） | **已建（2026-11-26）**：`mainserver` 的 `user.item` 包。可用 = 物品库已配置 **且** JSONL 配置已装载（缺哪个由 `unavailableReason()` 说清并写进启动日志）；**写入口（2026-11-27 已开放）**：可用时登记互调操作 `user.item.grant`，不可用时不登记（对端看到 `UNSUPPORTED`，不是「被业务拒绝」）；**8 条用例** |
| `config-studio` 可视化 | **已建（2026-11-27）**：`ConfigStudioService` + `ConfigStudioMain`（JDK HttpServer，不引 Boot）+ 前端 Vue 3.5.48 / Element Plus 2.14.10 / Vite 8.4.6（产物构建期生成到 `target/generated-resources/studio/`，不进仓库）；用例见 `tools/config-export/src/test` |
| 运营参数落库生成器（`ParamPublish*`） | **已建（2026-11-27，只有 base 写入）**：`ParamRow` / `ParamOverride` / `ParamPublishPlan` / `ParamPublishPlanner` / `ParamSnapshots` / `ParamPublishMain`；**16 条用例**（planner 11 + CLI 5）；真库端到端已验证（见 §10）。**未建**：GM 写路径 |
| 运营参数读取（`misc.configparam`） | **已建（2026-11-27）**：`ConfigParamStore` / `JdbcConfigParamStore` / `ConfigParamMerger` / `ConfigParamBase` / `ConfigParamOverride` / `ConfigParamValue`；**16 条用例**（合并 7 + 真库 9，真库实测全绿）。**未接**：游戏服的消费方 |
| 运营参数覆盖写入（`misc.configparam.publish`） | **已建（2026-11-27）**：`ConfigParamOverrideWriter` / `JdbcConfigParamOverrideWriter`（先撤销旧的、再插入，同一事务；撤销不删行）；**7 条真库用例** |
| GM 运营参数接口（`gm.configparam`） | **已建（2026-11-27）**：`GET`（`GM_VIEWER`）/ `PUT` / `DELETE`（`GM_OPERATOR`）；白名单、到期上限、失败码映射；**18 条用例** + `GmApplicationTest` 2 条；界面第 5 个页面「运营参数」；**默认关闭** |
| 游戏服运营参数（`mainserver` 的 `module.activity.config` 包） | **已建（2026-11-27；2026-11-30 移到活动模块）**：`GameParamDb` / `GameParams` / `GameParamCache`，挂进 `ActivityConfigCaches`（状态进 `reload_config` / `print_info`）；**20 条用例** + 真库探针实测。**第一个业务消费方（2026-11-29）**：刷库节奏 |
| 通用 write-behind 抽象（`misc.writebehind`） | **已建（2026-11-29）**：`FlushTarget` / `FlushPolicy` / `FlushRegistry` / `FlushSpill` / `FlushParamSource` / `FlushNotice`；**25 条用例**。游戏服侧 `ItemFlushTarget`（7 条用例）+ `FlushRuntime`（状态进 `print_info` / `reload_config`）+ 关服排空与落盘兜底 |
| `export/README.md` 登记表 | **已建（2026-11-26）**：13 个产物的登记表（工作簿 / Sheet / 产物 / 主键 / id 段 / owner / 父键 / 状态）+ 写侧与读侧的用法 |
| 各表 schema 声明 | `export/物品/item.prop.table.xml` 已建（工作簿级描述符：基础货币 → `currency`、材料 → `stuff`，实测通过）；其余 11 个产物待建。`碎片` 被数据挡住：39 列里第 20~22 列没有表头却有数据（工具按「有数据但没声明」拦下），要先在 Excel 里清掉这三列 |

**已验证（2026-11-26）**：

- `mvn -pl config-schema,tools/config-export test` → **85 条用例全绿**（8 + 77），`BUILD SUCCESS`；
- **真实工作簿端到端**（`game-platform/export/物品/物品表.xlsx` 的 `基础货币` Sheet，190 行 × 16 列，
  声明 16 个字段）：**0 条错误、1 条警告**（63 个公式单元格汇总成一条）；
  导出 `currency.jsonl` **188 行**，键按声明顺序、空值省略、数字不带小数点；
  **两次导出 `currency.jsonl` 与 `manifest.jsonl` 的 sha256 完全相同**；
- **三条「声明与表对不上」的守卫**（`SchemaBinderTest`）：声明了但表里没这列、
  表里有数据但没声明、表头中文名重复；
- **插列不错位**（`插入一列不会让整表错位`）：在「编号」与「物品上限」之间插一列「备注」后，
  值仍按列名对上；
- **敏感性验证 1:1**：把 `SheetValidator` 的整数上界检查临时改成 `return true`，
  `整数越界报出列名与期望` 立即失败（`expected:<1> but was:<0>`）；还原后
  **删掉 `target/classes` 与 `target/test-classes` 重跑**（确认真的重新编译）→ 全绿。

**实现过程中发现的三个真实缺陷（已修）**：

1. 类型文法原来写 `string:<=20`，而 `<` 在 XML 属性里**非法** —— 描述符一写就报
   「元素类型必须由匹配的结束标记终止」。上界统一改成 `..N`。
2. 一个工作簿多个 Sheet 时，产物名不能都等于工作簿名 —— 补 `Sheet/@table`。
3. 公式单元格原本逐格报错，实测一张 188 行的表有 **950 个**公式，把真正的问题全淹了；
   改成**按表汇总成一条**。同时修了「被跳过的 Sheet 也在报问题」的编排顺序错误。

**读侧落地与复跑（2026-11-26，描述符移入 `config-schema` 之后）**：

- `mvn -pl config-schema,tools/config-export,misc test` → **299 条全绿**（`config-schema` 8 +
  `config-export` 77 + `misc` 214；跳过的 2 条是需要真实数据库的 JDBC 用例）；
- 读侧第一版（按描述符校验的 `JsonlLoader`，**已删除**）第一次编译后暴露一个真实缺陷：
  它在校验之后**照样**把行交给 `fromJson`，于是「id 不是整数」变成一句与行号无关的
  `NumberFormatException`，「缺必填字段」变成 `NullPointerException`。当时的修法是
  「不合格的行不再交给 `fromJson`」+ 把 `fromJson` 的 `RuntimeException` 包成带行号的问题。
  **这两个结论在现在的 `JsonlReader` 里仍然成立**（行内失败一律带行号、一次报全）；
- CLI 端到端复跑（`export/物品/item.prop.table.xml` + 真实工作簿）：`currency.jsonl` 188 行，
  sha256 = `476ad948213890ea797149033c47b17b6e150c9148cb8f5df55517c00467039b`，
  **与描述符移入 `config-schema` 之前记录的 `476ad9482138…` 完全一致**；
  两次导出 `currency.jsonl` / `manifest.jsonl` 的四个 hash 全同。

**第一个消费方（`currency`）与第二张表（`stuff`）已接上（2026-11-26 下午）**：

- `mvn -pl config-schema,misc,mainserver test` → **797 条全绿**（`config-schema` 8 +
  `misc` 221 + `mainserver` 568；跳过的 13 条是需要真实数据库 / 外部环境的用例）；
- **端到端（真实产物）**：`export/物品/item.prop.table.xml` 一次导出两个产物
  （`currency.jsonl` 188 行、`stuff.jsonl` 15 行，清单两条记录）→
  `-Dcom.zyd.game.jsonlConfigDir=<目录>` → `JsonlConfigInitial` 两阶段装载 →
  `CurrencyCatalog.get(1101001)` = 铜钱、`StuffCatalog.get(2500001)` = 牧草；
- **破坏性验证**：篡改**第二张**产物（`stuff.jsonl` 末尾加空格，清单未改）→ 启动失败，
  消息同时给出清单哈希与实际哈希，且两张表都**没有**被装上（两阶段装载）；
- **整条链（真实产物 → `ItemCatalog` → `UserItemService`）**：1105103「组队闯关挑战门票」
  的真实配置是 `物品上限=30`：发放 20 → SUCCESS；再发 20 → `EXCEED_LIMIT`（持有仍是 20）；
  再发 10 → SUCCESS（正好 30）。铜钱（配置里没有 `limit` 键 = 不限）可发 1000000；
  材料 99999 通过（材料没有持有上限列）；不存在的定义回 `DEFINE_NOT_EXIST`。
- **「不校验业务不需要的东西」有 1:1 用例**（`CurrencyTableTest.展示字段与多余键不参与校验`、
  `StuffTableTest.服务器不读的字段与多余键不参与校验`）：品质填 99、多一个未知键都通过；
  子类填 9、上下架填 2、堆叠上限为负必须报错并指名列。

## 14. 实现设计

### 14.1 模块边界：写侧与读侧分开

```
Excel ──[config-export]──▶ .jsonl ──[misc 加载器]──▶ 内存模型
        （写侧，工具进程）              （读侧，服务器进程）
```

| 侧 | 模块 | 依赖 | 说明 |
|---|---|---|---|
| 契约 | `config-schema` | **零第三方** | 描述符与类型文法（写侧用）；`ConfigProblem`（两侧都用 —— 它是问题的形状，不是规则） |
| 写侧 | `config-export` | POI | 只在开发机/构建机跑，**不进服务端运行时** |
| 读侧 | `misc` | gson（已钉 2.8.9） | 启动时读取 + **读取时的业务校验**（§8.2；规则由消费方给） |

**为什么契约要单独一个模块**（三个选项的取舍）：

| 方案 | 优点 | 缺点 |
|---|---|---|
| 契约放 `misc`，工具依赖 `misc` | 不加模块 | 工具背上 Hikari / Jedis / slf4j；依赖方向是「工具 → 领域」 |
| **契约放零依赖的 `config-schema`** | 两侧都能只依赖一个纯数据模块（写侧用描述符，读侧用 `ConfigProblem` 的形状）；方向干净 | 多一个模块 |
| 契约放工具，加载器自己写校验 | 模块最少 | **schema 变成两份，必然漂移** —— 这正是要避免的 |

取第二个：`config-schema` 与 `base-util` 同一个定位（谁都可以依赖它，它不依赖谁）。

### 14.2 写侧类清单（`config-export`）

| 类 | 职责 | 依赖 POI |
|---|---|---|
| `SheetDescriptor` / `TableDescriptor` | 描述符模型（Sheet 匹配、行号、字段声明） | 否 |
| `DescriptorParser` | 描述符 XML → `TableDescriptor`（严格拒绝未知属性/元素，XXE 关闭） | 否 |
| `Columns` | 中文列名 → 列号（按名定位，插列不错位） | 否 |
| `SchemaBinder` | 声明 + 网格 → `SheetSchema`（声明缺列 / 数据未声明 / 列名重复三条守卫） | 否 |
| `SheetGrid` | 原始网格（`null` = 空，`""` = 空串）+ 读取期问题 | 否 |
| `SheetValidator` | 单表校验（§8.1 第 1~4 条） | 否 |
| `CrossSheetValidator` | 跨表校验（§8.1 第 5~6 条） | 否 |
| `SheetPreview` | 渲染成对齐文本（前 N 行），**不依赖 schema** | 否 |
| `SheetSource` | 端口：读工作簿 → `List<SheetGrid>` | 否 |
| `XlsxSheetSource` | POI 实现（合并单元格 / 公式 / 日期 / 空 vs 空串） | **是** |
| `JsonlWriter` | 产物写出（§12.1.1 的 12 条） | 否 |
| `ManifestWriter` | 版本 + sha256 + 行数 | 否 |
| `ConfigChecker` | 门面：读 → 解析 → 校验 → 跨表校验 | 否 |
| `ConfigExportMain` | CLI：`check` / `preview` / `export` | 否 |

**只有 `XlsxSheetSource` 依赖 POI** —— 这一条决定了「用例不需要 xlsx 就能测全部规则」。

### 14.3 描述符格式（XML）+ 类型文法

```xml
<Table name="item.prop" workbook="item.prop.xlsx">
  <Sheet name="道具" table="prop" labelRow="1" dataStartRow="3">
    <Field name="id"    column="编号"     type="int"     key="true"/>
    <Field name="limit" column="物品上限" type="int:>=0" default="0"/>
  </Sheet>
</Table>
```

| 属性 | 含义 | 必填 |
|---|---|---|
| `Table/@name` | **工作簿标识**（只用于报错定位，不是产物名）。产物名在 `Sheet/@table` | ✓ |
| `Table/@workbook` | 源文件名，**相对描述符所在目录**解析（`ConfigChecker.check` 的约定） | |
| `Sheet/@name` | Sheet 名**正则，整串匹配**（写精确名最安全；`道具.*` 会连「道具使用说明」一起命中） | ✓ |
| `Sheet/@table` | **产物名**（`prop` → `prop.jsonl`，也是 `ref(...)` 里的名字）。一个工作簿多个 Sheet 时必填 —— 否则产物文件名互相覆盖 | ✓ |
| `Sheet/@labelRow` | 中文列名所在行 | 默认 1 |
| `Sheet/@dataStartRow` | 数据起始行 | ✓ **必须显式写** |
| `Field/@name` | 产物键 | ✓ |
| `Field/@column` | 中文列名 | ✓ |
| `Field/@type` | 类型文法 | ✓ |
| `Field/@key` | 是否主键 | |
| `Field/@optional` | 可空 | |
| `Field/@default` | 空单元格取的值（**有默认值即可空**） | |

未知属性 / 未知元素一律报错：拼错的属性若被忽略，后果是「配了没生效」，而产物看起来完全正常。

**类型文法**（固定；不含 `<`，可直接写进 XML 属性）：

```
int   int:>N   int:>=N   int:..N   int:A..B
decimal   bool   string   string:..N   date
enum(a,b,c)   ref(sheet)   ref(sheet)!
```

末尾 `?` = 可空；`ref(sheet)!` 的 `!` = 父表每个主键都必须在子表出现至少一次（§8.1 第 6 条）。

**上界用 `..N` 而不是 `<=N`**：`<` 在 XML 属性里非法，写成 `string:<=20` 会得到
「元素类型必须由匹配的结束标记终止」，报错指向那一行却完全看不出是小于号的问题（实测踩到）。

### 14.4 读侧契约（`misc`）

**目标形状（2026-11-26 定）：读取与业务校验在同一趟，规则由消费方给。**

```java
public interface JsonlTable<T> {
    String tableName();
    /** 读一行 + 这一行必须满足的业务约束；不合格就抛（带列名与期望）。 */
    T fromJson(JsonObject row);
    /** 主键（复合主键自行拼接）；返回 null = 这张表不按主键索引。 */
    default String keyOf(T row) { return null; }
}

public final class JsonlReader {
    public static <T> LoadedTable<T> read(Path file, JsonlTable<T> table);
}

public record LoadedTable<T>(String tableName, List<T> rows, Map<String, T> byKey) { }
```

设计要点：

- **`fromJson` 就是校验点**：它读的字段就是业务需要的字段；它不读的键（多出来的键、
  顺序、列数）不检查。这样「校验什么」自动等于「业务要什么」，不会随公共规范漂移。
- **读侧不读描述符**：`config-schema` 在读侧只提供 `ConfigProblem`（一条问题的形状）。
  字段名在消费方的 `fromJson` 里是字符串字面量 —— 这是**有意的重复**：让服务器在启动期
  解析描述符文件，等于给它加一个它不需要的文件依赖。两侧对齐靠「产物本身就是契约」：
  导出侧改了字段名而读侧没改，产物里就没有那个键，`fromJson` 立刻报「缺少字段」。
- **键索引在读取时建一次**，读取侧不重复 join（对应 §1.1「读取易」）；主键由消费方声明。
- **失败要一次报全**：遍历完全部行再抛（配置错误往往成批出现），每行捕获的异常都补上行号。

**现状（2026-11-26 已按上面的形状落地）**：`misc.config.jsonl` 的
`JsonlTable` / `JsonlReader` / `LoadedTable` / `ConfigRowException` / `ConfigLoadException` /
`JsonlManifest`；`JsonlReaderTest` 10 条 + `JsonlManifestTest` 8 条。
原来的「结构闸门」（按描述符做类型 / 必填 / 枚举 / 未声明键检查）已删除 —— 那些检查属于写侧。

**前两个真实消费方**：`mainserver` 的物品模块（2026-11-30 按物品类型分包）——
`module.item.currency` 放 `CurrencyConfig` / `CurrencyTable` / `CurrencyCatalog` / `CurrencyItemSource`，
`module.item.stuff` 放同类内容；通用机制在 `config.jsonl`：`JsonRowValues`（取值与整数/范围检查）、
`TableHolder`（表快照）、`JsonlConfigInitial`（启动链一步，`-Dcom.zyd.game.jsonlConfigDir`，默认关闭；
**两阶段装载**：先全部读完再逐个安装，任何一张失败都不会留下半装载）。
用例 30 条。

另外 `module.item.JsonlItemCatalog` 把这两张表接成 `misc.item.ItemCatalog`（9 条用例）：
货币的「物品上限」→ `ItemDefine.maxAmount`（0 = 不限），材料没有持有上限列 → `maxAmount=0`
（**不拿单格堆叠上限取代**）。`UserItemService` 的 `catalog` 参数直接传
`JsonlItemCatalog.INSTANCE` 即可 —— 上限校验就来自这里。

### 14.5 实施顺序（每步都能编译、能测）

1. ✅ `config-schema`：`FieldSpec` / `SheetSchema` / `ConfigProblem` / `TypeText`（零依赖）
2. ✅ `config-export`：`SheetGrid` + `SchemaBinder` + 两个校验器（**不碰 POI**，用例喂网格）
3. ✅ `config-export`：`XlsxSheetSource`（POI）
4. ✅ `config-export`：`SheetPreview` + `ConfigChecker` + CLI
5. ✅ `config-export`：`JsonlWriter` + `ManifestWriter` + `ConfigExporter`
6. ✅ `misc`：`JsonlReader` + `JsonlTable.keyOf` + `JsonlManifest`（读取 + 业务校验一体，18 条用例）
7. ✅ 前两张表接进 `mainserver`：`currency` + `stuff`（`JsonlConfigInitial` 两阶段装载 +
   各自的 `JsonlTable` 实现 + Catalog）
8. `config-studio`：可视化（Spring Boot 静态页，可嵌入 `gm`）

### 14.6 验收判据

1. 同一份 Excel 两次导出，**`sha256` 相同**；
2. 给 `道具` sheet 加一列后重导，**只有 `prop.jsonl` 的 `sha256` 变化**，其余产物不变；
3. 校验报告能定位到 **Excel 行号 + 中文列名**（不是产物行号）；
4. 加载期能抓住「填错列」：`useType=None` 却填了 `paramCount` → 启动失败并指名；
5. 破坏性验证：把某 `ChooseBox` 的子表删空 → 加载期启动失败并指名是哪个物品。

## 15. 待办

1. 定战斗 AI 的 phase 与参数（决定「同行参数列」还是「按 phase 拆表」）。
2. 确认技能效果是否需要第 4 层（武将 → 技能 → 技能等级 → 效果）。
3. ✅ 建 `config-schema` 与 `config-export`（按 §14.5 的顺序，2026-11-26 完成）。
4. ✅ 建 `export/README.md` 登记表（工作簿 → 产物 → id 段 → owner → 父键，2026-11-26 完成）。
5. ✅ 读侧目标形状 + 前两张表（`currency` / `stuff`）+ 物品定义桥 `JsonlItemCatalog`（2026-11-26，见 §14.4）。
6. ✅ `UserItemService` 的生产装配（2026-11-26）：`UserItemRuntime` 由 `ItemStoreExtension`
   装配与拆除；**可用 = 物品库已配置 且 JSONL 配置已装载**，缺哪个写进启动日志。
   写入口已于 2026-11-27 开放（ITEM04）：可用时登记互调操作 `user.item.grant`，
   见 `generic-item-system-2026-11-24.md` 的 ITEM03/04。
7. ⏸ **暂停按旧工作簿继续迁表（2026-11-26 用户定）**：旧工作簿里有几张表不是新工程想要的，
   继续机械迁移等于把旧设计搬进来。已迁的 `currency` / `stuff` 留作样板；
   以后要加的表**按新工程的需要重新设计**，再用同一套工具链（描述符 + 消费方 + 用例）。
   附注：`piece`（碎片）在旧工作簿里也被数据挡住（39 列里第 20~22 列没有表头却有数据）。
8. 🟡 **跨表业务校验（2026-11-27 骨架已建）**：`ConfigCrossTableChecks` 在「读完未安装」处跑，
   失败则启动失败且一张表都不装；当前生效的规则是「同一 `ItemType` 下定义 id 不重叠」
   （今天恒真，守的是 `prop`/`piece` 迁入后的多来源）。
   **仍未实现**：孤儿行、父表完整性、`useType=None` 却填参数 —— 缺的是 `prop` /
   `conversion` / `material_condition_scheme` 这几张表，不是缺代码。
9. ✅ **物品写入口开放**（ITEM04，2026-11-27）：服务端 `user.item.grant` + GM 侧受理状态机；
   审批流、游戏服侧「库存与命令结果同一原子边界」仍未做，见
   `generic-item-system-2026-11-24.md` 与 `reliable-delivery-design-2026-11-24.md`。
10. ✅ **可视化 `config-studio`（2026-11-27 完成）**：JDK HttpServer + Vue 3 / Element Plus（Vite 构建，
    产物构建期生成、不进仓库）；目录点选、产物目录自动推导为**描述符根的同级 `common_conf`**；多工作簿合成一份清单。
    详见 §11 与 `tools/config-export/src/test/.../StudioBundleTest`（校验产物进入 classpath）。
11. ✅ **发布/落库（2026-11-27 全链路完成）**：`ParamPublishMain`（只写 base 的增量 SQL + 遮蔽报告）→
    `misc.configparam`（`override ?? base` 合并）→ `misc.configparam.publish`（覆盖写入，
    先撤销旧的再插入、同一事务）→ GM 的 `/api/gm/config-params` 三接口 + 界面第 5 个页面 →
    **游戏服侧** `GameParamDb` / `GameParams` / `GameParamCache`（`-Dcom.zyd.game.params.dbProperties`，
    默认不启用，挂进 `ActivityConfigCaches`，状态出现在 `reload_config` / `print_info` 应答里）。
    **剩下**：还没有业务决策读这些参数（需要一个产品决定）。
12. ✅ **ENV 的 `DEBUG` 热更桥**（2026-12-11）：`mainserver` 的 `EnvLogLevelBridge`（键语义与
    跳过规则，5 条用例）+ `Log4jLevelSetter`（`Configurator.setLevel` / `setRootLevel`），
    由 `GameParamCache` 每次成功加载后的回调驱动（`ActivityConfigCaches` 读 `ENV` 行）。
    标了 `RestartRequired=1` 的行不热更；非法级别名刷新期保留当前级别 + WARN，不静默降级。
