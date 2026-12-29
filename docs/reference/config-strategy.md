# 配置方案（内容表 / 运营参数 / 常量）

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

## 0. 一句话

**配置按「谁需要改、多久改一次」分成三层；编辑面统一用 Excel；拆分粒度按「人」和「sheet」，
不按「表」；校验必须在导出期一次报全，带 Excel 坐标。**

## 1. 决策状态总表

推翻任何一条之前，先读对应章节里「为什么」与实测数字。

| # | 决策 | 状态 | 章节 |
|---|---|---|---|
| D1 | 配置分三层：内容表 A / 运营参数 B / 结构常量 C | **已定** | §2 |
| D2 | 内容表 A **不进数据库** | **已定** | §2 |
| D3 | 一张表不得跨两个通道（文件 + 库） | **已定** | §2 |
| D4 | 配置（所有人共用的定义）与玩家数据（某人自己的状态）分开存放 | **已定** | §3 |
| D5 | schema 放描述符（XML），Excel 只填数据 | **已定（2026-11-25 修订）** | §4 |
| D6 | 工作簿按「人」拆、sheet 按「模块」拆、schema 按「sheet」声明 | **已定** | §5 |
| D7 | 每个子模块一个产物文件，父子用外键，外键层数 ≤ 3 | **已定** | §6 |
| D8 | 每个类型独立字段集；**不抽公共字段组** | **已定** | §7 |
| D9 | 导出期校验清单（8 条） | **已定** | §8 |
| D10 | 运营参数双写者：`config_param`（导出写 / GM 一键发布）+ `config_override`（GM 写） | **已定**（2026-12-09 加 GM 写 base 的第二条路径） | §9 |
| D11 | 导出落库生成**增量 SQL**，工具不直连生产库 | **已定** | §10 |
| D12 | 导出操作要可视化（`config-studio` 本地 Web，复用 gm 的 Boot 栈） | 方向**已定**，实现**待定** | §11 |
| D13 | 服务端产物格式：**JSONL**（客户端产物仍为 JSON） | **已定（2026-11-25）** | §12.1 |
| D14 | 嵌套的载体规则：数量 1 → 同行参数列，数量 N → 子表 | **已定（2026-11-25）**；**技能效果已确认不需要第 4 层**（`battleSkillId` 是引用，2026-12-02 核对 `hero.xml`）；**战斗 AI 缺表**（本仓库无该配置，待产品/战斗策划提供） | §12.4 |
| D15 | 工作簿规模上限（≤12 sheet / ≤5 万行） | 待验证 | §5 |
| D16 | 值变换范围：只支持「同值不同写法」（默认值 / 枚举别名） | **已定**（2026-11-25），实现待定 | §4.4.1 |
| D17 | 描述符持有 schema 与布局；Excel 只填数据 | **已定**，已实现（`TableDescriptor` / `SheetDescriptor` / `DescriptorParser` / `SchemaBinder`） | §4.2 / §14.3 |

### 1.1 判据与优先级（2026-11-25 定）

四条判据，**顺序即优先级**。前三条冲突时，按顺序取舍：

| 优先级 | 判据 | 具体含义 |
|---|---|---|
| 1 | **配置是否容易** | 策划填写成本：要开几个文件、要不要记约定、能不能拖拽填充 |
| 2 | **读取是否容易** | 加载与访问代码：要不要 join、要不要建索引、一行能不能拿全 |
| 3 | **落库是否容易** | 能否直接映射成 DB 行、能否按元素 `WHERE` 到 |
| 4 | 配置期能否检查 | 检查不到就交给**加载期**或运行期，不为了校验牺牲前三条 |

**为什么校验排在最后**：校验分三档，只有第一档要占「配置容易」的预算。

| 档 | 谁执行 | 影响书写体验 | 结论 |
|---|---|---|---|
| **导出期**（策划主动跑工具看报告） | 策划 | **影响** | 只报明显错（重复主键、类型不符、悬空外键） |
| **加载期**（服务器启动遍历一遍） | 自动 | **不影响** | **必须保留**——已经要把所有行读进内存，检查几乎免费 |
| 使用期（运行中触发） | 自动 | 不影响 | 最晚，代价最大 |

**关键**：加载期检查不需要策划配合，砍掉它省不到任何书写成本，只会把问题推到更难查的地方。
所以口径是「**导出期宽松，加载期严格，使用期兜底**」。

### 1.2 载体决策规则（2026-11-25 定）

> **数量为 1 → 同行参数列；数量为 N → 子表。**

| 场景 | 载体 | 依据 |
|---|---|---|
| 一对一 / 一对多，字段固定 | 子表，一行一记录 | 书写就是普通表格；读取建一次索引；落库一行一记录 |
| **变长数组**（N 个同类元素） | **子表** | 宽表列数爆炸（实测 3 与 521 并存）；字符串无法按元素查询 |
| **异构，但每种类型只有 1~2 个值** | **同行参数列** + 运行期 `switch` | 一张表填完、零索引、固定列；拆表反而要 join |
| 异构 + 内嵌变长 | 同行列 + 子表 | 上面两条的组合 |
| 表达式 / 脚本串 | 原样字符串 | 它本来就是代码，不是配置 |

**为什么不「按类型拆表」**：在「读取易」这一条上，同行参数列是零索引、零 join，
而拆表要建 `Map<ownerId, List<row>>` 并处理「某类型没有子行」。除非类型多到同行列变得稀疏，
否则同行更好。

**为什么不用「一格塞字符串」**（如 `useEffectParam="5023001:1"`）：
书写最省事，但读取要自己解析、落库不能按元素查询（`LIKE '%1460005%'` 会误匹配 `14600050`）。
**书写省的事，读取与落库要还两遍。**

## 2. 三层分法

| | 内容表 A | 运营参数 B | 结构常量 C |
|---|---|---|---|
| 例子 | 武将、等级属性、物品定义、掉落、关卡 | 开关、概率、上限、活动时间 | 枚举名、cmd、与代码强耦合的 id 段 |
| 载体 | **文件（进发布包）** | **DB** | 代码 |
| 谁改 | 策划，随版本走 | 运营，发版之外 | 程序 |
| 生效 | 启动时加载进内存 | 周期刷新 | 重启 |
| 需要 diff / 回滚 | 必须 | 不需要（要的是审计） | 必须 |
| 需要审计「谁改的」 | 不需要 | 必须 | 不需要 |

**判据一句话**：*这张表需要在不发版的情况下改吗？* 不需要 → 文件；需要 → 库。

### 2.1 为什么内容表不进库（六条，都是实际代价）

1. **两份真相**：库里的值与 git 里的 Excel 会漂移，且没人能回答「线上跑的是哪一版」——
   除非再加版本列 + 校验 + 归档，等于给静态数据背一整套运维。
2. **丢掉 diff 与回滚**：`UPDATE` 没有 diff；回滚要另建历史表。文件有 git，这是白送的。
3. **发布变重且不原子**：几万行内容表逐行写库，中途失败就是半个版本；文件随包发布天然原子。
4. **启动依赖数据库**：读配置要先连库，连不上就起不来。
5. **隔离丢失**：库共享 → 测试服与正式服容易互相污染；文件按包分发，天然隔离。
6. **谁能改的问题**：库表谁都能连上去改（DBA、运维、临时脚本）；内容表在文件里，改它必须过代码评审。

DB 唯一真正的优势是「不发版改变 + 可审计 + 可限权」，这恰好只对 B 层成立。
**把内容表放库，是把 B 层的机制强加给 A 层的数据。**

### 2.2 一张表不得跨两个通道

如果一张表 95% 静态、只有一列需要热更，**不要**把它拆成「文件 + 库」两半：
改文件不生效（库里那一列盖着）、改库不生效（重载时被文件覆盖），
而两种情况下日志都一切正常——这是「配了不生效」最常见的来源。

做法：把那一列**搬出去**成为 B 层的独立键（例：`activity.101.openCost`），表本身整张留在 A 层。

## 3. 配置与玩家数据必须分开

同一个领域里两者并存，名字里都有「物品」，很容易被合成一张表：

| 例子 | 是什么 | 存放 |
|---|---|---|
| `user_z<originZoneId>.user_item` | 某个玩家的持有量 | **库**（玩家数据，按 `userId` 归属分片） |
| `ItemCatalogFile` / 物品定义表 | 哪些物品合法、上限多少 | **文件**（配置） |

**判据：这一行是「所有人共用的定义」还是「某个人自己的状态」？** 前者文件，后者库。
合在一起的后果：配置变更要写玩家表所在库（发版变成数据迁移）；回滚配置要动玩家数据（风险不同量级）。

## 4. 编辑面：Excel 表头约定

### 4.1 现状（实测 `game-platform/export/物品/物品表.xlsx`，2026-11-25）

- `道具` sheet：**1460 行 × 43 列**，第 3 列表头是空的（无名间隔列）
- `基础货币` sheet：190 行 × 16 列
- 表头只有两行：**r1 = 中文列名**，**r2 = 填写说明**（自由文本，里面混着枚举定义与 id 段约定），r3 起是数据
- 整个工作簿 15 个 sheet → 13 个产物

r2 的说明里已经在做「类型/枚举」的工作，但**是自由文本，机器读不了**：

```
1：力量
2：敏捷
3：智力        ← 填 4 也查不出来
12_xx_xxx（120 是道具段）   ← id 段约定只存在于人脑
```

### 4.2 目标约定：Excel 只填数据，schema 在描述符里

| 行 | 内容 | 工具读吗 |
|---|---|---|
| 1 | 中文列名 | **读** —— 用它定位列（描述符里 `column="物品上限"` 指的就是它） |
| 2 | 填写说明（自由文本） | 不读 |
| 3+ | 数据 | 读 |

**没有「字段名行」，也没有「类型行」**：字段名、类型、默认值、是否可空全部写在描述符 XML 里。
这不是新发明——旧工具就是 `id="${编号}"` 这个思路，它做对的地方保留（见 §4.4）。

两条硬性要求：

1. **按中文列名取值，不按列号**——插一列不会让整表错位（用例 `插入一列不会让整表错位`）。
2. **中文列名不能重复**——按列名定位时，重复的第二列永远读不到（工具报错）。

### 4.3 字段名不用重新起：现有描述符里已经有映射

`export/物品/物品表.xml` 里已有现成的「中文列名 → 英文属性名」：

```xml
<Currency id="${编号}" name="${名字}" subType="${子类}" quality="${品质}"
          stackLimit="${堆叠上限}" isUsing="${上下架}" origins="${获取途径}"
          limit="${物品上限}" sendMailOnReachLimit="${超出上限发邮件}"/>
```

仓库里共 476 个这类描述符，一条正则即可抽出映射，用来生成各表描述符里的 `column` / `name`。
额外收益：字段名与老服完全一致，将来对账不用再翻译一次。

### 4.4 能自定义什么、不能自定义什么（2026-11-25 定）

旧描述符（476 个 XML）提供四类自定义。逐条对照，**大部分不是被砍掉，而是换了位置**：

| 旧能力 | 旧写法 | 新方案 | 为什么换 |
|---|---|---|---|
| **布局 / 行过滤** | `startRowIndex="2"`、`ignoreRowStrategy`、`sheetNameRegex` | 描述符里的 `labelRow` / `dataStartRow` / `Sheet@name`（正则） | 排版习惯每个工作簿都不同，**必须可配** |
| **字段名映射** | `id="${编号}"` | 描述符里的 `column="编号" name="id"` | 同一件事，但不再拼模板：类型、默认值、可空都写在同一行声明里 |
| **值变换** | `expr:if(strcmp(${上限},'null')==0,'0',...)` | 只支持「同值不同写法」（见下） | 见下 |
| **输出模板** | `<Prop id="..." limit="..."/>` | 固定键序 + 多 writer | 模板 = 第二份 schema；键序由声明顺序决定 |

**原则：位置可配，语法固定。** 位置是排版习惯，语法是我们定义的语言——
后者若也可配，就会出现「这个工作簿这么写、那个工作簿那么写」，工具与文档永远对不齐。

#### 4.4.1 值变换只支持两类

两者都是「**同一个值的不同写法**」，不引入第二份真相：

1. **默认值**：`int:>=0=0` —— 空单元格取 0；
2. **枚举别名**：`enum(true=上架,false=下架)` —— 表里写中文，产物写规范值。

**不支持**：`expr:if(...)`、派生字段（`hp = level * 100`）、单位换算。
理由：它们都是「**从别的值算出这个值**」，等于把业务逻辑放进配置 ——
配置里一份、代码里一份，谁生效取决于谁后改，而且改错了不会报错。

旧描述符里绝大多数 `expr:if` 是 `null → 0`，那是**数据脏**（单元格里是字面量 `"null"`），
应当由工具报出来让策划改，而不是静默补成 0：静默补的后果是「以为配了 0、其实是空」，
而 0 与空在业务上常常含义不同（例如 `limit=0` 表示不限）。

#### 4.4.2 多输出用多 writer，不用多模板

一份解析结果 → 服务端 JSONL / 客户端 JSON / 翻译表，各一个 writer。
旧工具是每个输出一份描述符（476 个 XML 对应约 100 个 Sheet），这是它最大的维护负担：
**同一列的映射改一次要改 N 个描述符，改漏一个就只有一个输出错**。

#### 4.4.3 逃生口

某张表真的需要特殊变换 → **给它写一个专用 writer**（就像今天的 `ItemCatalogFile` 是手写的），
不要为它给所有表加一套表达式语言。通用路径覆盖大多数表，剩下的用代码，
这样「特殊」是可数的，而不是一种人人都得学的语言。

### 4.5 现状的四个具体缺陷（旧导表方案）

旧工具也提供了 4.4 里的那些能力，但落地时有四个缺陷：

1. **工具不在仓库、也不在本机**：脚本调用 `../../tool/excel-convertor/...`，
   即 `G:\tool\excel-convertor`，**实测不存在**；脚本是 Python 2（`reload(sys)`、`pysvn`），
   `set_java_path.bat` 指向 `jdk1.8.0_25`。
2. **描述符是第二份只有程序能写的产物**：`${列名}` 模板 + `expr:if(strcmp(...))` 小语言，
   改一个列名就静默变空。
3. **零校验**：模板只是文本替换，全角数字、被 Excel 转成日期的单元格、拼错的枚举都能进产物。
4. **报错行号对不上 Excel**：生成物的第 137 行 ≠ Sheet 的第 137 行。

## 5. 拆分粒度

### 5.1 三条规则

> **工作簿按「人」拆，sheet 按「模块」拆，schema 按「sheet」声明。**

三者各自解决一个问题，互不替代：

| 目标 | 靠什么达成 | 需要拆工作簿吗 |
|---|---|---|
| 加字段不波及其他类型 | **schema 按 sheet 独立** | 不需要 |
| 两个策划改不同模块不冲突 | 按 owner 拆 | 需要 |
| Excel 不卡、打开快 | 按规模拆 | 超大才需要 |
| id 段不混 | 按 id 段拆 | 需要 |

Excel 的列本来就是 per-sheet 的：给 `道具` sheet 加一列，`材料` sheet 一个格子都不会变。
所以「加字段污染」只发生在 schema 是 per-workbook 的时候。

**拆工作簿的条件（任一满足才拆）**：① owner 不同；② id 段不同；
③ 规模超限（sheet > 12 或总行数 > 5 万，D15 待验证）。

### 5.2 为什么不是「一个模块一个工作簿」

13 个物品类型 + 13 个武将子模块 + 二十个领域，按「一模块一工作簿」会到 200+ 个 `.xlsx`。
实际按 owner 拆只需要 15~25 个：

```
export/
  item/
    item.currency.xlsx   1 个 sheet    ← 数值策划
    item.prop.xlsx       8 个 sheet    ← 系统策划（道具/材料/碎片/时效…各自独立字段）
    item.rule.xlsx       4 个 sheet    ← 规则类
  hero/
    hero.base.xlsx       4 个 sheet    ← 基础/等级/成长/星级
    hero.battle.xlsx     6 个 sheet    ← 技能/天赋/羁绊/觉醒/装备槽/战斗 AI
    hero.present.xlsx    3 个 sheet    ← 皮肤/语音/剧情
```

大量小文件的代价按严重程度排：**导航**（最痛，用 `export/README.md` 登记表 + 工具搜索解决）>
观感（用目录与前缀命名解决）> git 膨胀（**小文件反而更省**：xlsx 是 zip，每次保存整个文件重写）。

「策划要开 8 个文件才能改完一个武将」在按模块分工的现实里不成立——策划只需要打开自己负责的 1~3 个工作簿。

## 6. 扁平化：每个子模块一个产物文件

### 6.1 结构

**表按「子模块」建，行才是按实体。** 一个武将 13 个子模块 → 13 张表，
不是 100 个武将 × 13 = 1300 张表：

```
heroSkill.jsonl   100 个武将 × 每个 10 个技能位 = 1000 行
heroTalent.jsonl  100 个武将 × 每个 8 个天赋   = 800 行
```

外键层数 **≤ 3**；超过就说明该把中间层合并（例：技能效果直接挂 `(hero, slot, level, effectIndex)`）。

### 6.2 实测：嵌套对评审的代价

同一处改动（改一个武将 10 级的 hp，20 级数据），都只有 1 行增删，
但**评审要读的字节数差 15 倍**：

| 排法 | 改 1 个值时的改动块 |
|---|---|
| 嵌套紧凑（一武将一行） | **1379 B**（必须读完整行才知道改的是哪级） |
| 扁平（一行一等级） | **89 B** |

嵌套只有两种排法，各有硬代价：

| | 紧凑（一实体一行） | 展开（一叶子一行） |
|---|---|---|
| diff 粒度 | 整块实体 | 一行 |
| 缩进参与 diff | — | 父块加一层 → 整块重排 |
| 体积（20 级） | 887 B | **1143 B**（+29%） |
| 定位 | grep 得到不完整块 | 可定位 |
| 合并冲突 | 两人改同一实体不同子行 → 同块冲突 | 不相干 |

扁平：1070 B / 20 行 / 一行一等级——体积与展开式嵌套相近，但 diff 与合并粒度最好。

## 7. 可定义性：每个类型独立字段集

### 7.1 规则

**一个产物文件 = 一个类型 = 一套字段。** 不给不同实体混用一个文件
（反例：`ItemCatalogFile` 那种 `currency.1=...` 与 `prop.101=...` 混排）。

### 7.2 不抽公共字段组

`currency` 与 `prop` 都有 `id / name / quality / isUsing / description`。
抽一个 `common` 组看起来 DRY，但**把耦合换了个地方**：改 `common` 就波及所有类型，
正好是要避免的事。**允许重复声明**，用只读的交叉检查挡住漂移：

- 同名字段**必须同类型**（`stackLimit` 在两张表都必须是 `int`）→ 不一致报错；
- 同名字段**允许语义不同**，但必须在 schema 里写出来。

### 7.3 语义差异是真实存在的（实测）

| 字段 | currency | prop |
|---|---|---|
| `stackLimit` | 全部 `0`（货币不占背包格） | `9999` / `99999`（真实单格堆叠上限） |

同名、同类型、不同语义。放在一张表里说明行写不清，拆分之后各写各的。

## 8. 校验清单（分两档，见 §1.1）

坐标格式：`工作簿 / Sheet / 行 / 列中文名 / 值 / 期望`。**同一档内必须一次报全**，
不允许「改一条、再导一次、再看下一条」。

### 8.0 严重级别（2026-11-26 定）

| 级别 | 含义 | 例子 | 拦导出 |
|---|---|---|---|
| `ERROR` | 产物会错，或者根本导不出来 | 类型不符、主键重复、悬空外键、声明缺列、数据未声明、列名重复、数据区合并单元格 | ✅ |
| `WARNING` | 产物仍然正确，但有风险或噪音 | 公式单元格、值首尾空白、数据中间空行 | ❌ |

判据：**这条问题会不会让产物「看起来正常但内容是错的」？** 会 → `ERROR`；只是有风险 → `WARNING`。

**为什么必须分两级**：实测一张 188 行的真实表有 **63 个**公式单元格（整本工作簿 950 个）。
把公式当错误，真实文件永远导不出来；当警告，它仍然出现在报告里，人可以选择改成常量。

### 8.1 导出期（策划跑工具，报明显错）

| # | 检查 | 为什么留在这一档 |
|---|---|---|
| 1 | 字段名重复、未知字段、缺必填字段 | 表头写错，工具连表都解析不了 |
| 2 | 类型不符（`int` / `decimal` / `bool` / `string` / `date`） | 一眼能改，早报早省事 |
| 3 | 范围与枚举（`enum(...)` 不在集合内） | 同上 |
| 4 | 主键唯一（单列或复合） | 重复键会让加载期静默覆盖 |
| 5 | 父键必须存在于父表（**悬空外键**） | 跨文件，加载期才发现会晚一整轮 |
| 6 | 父表有实体但子表**一行都没有** | 否则上线才发现这个武将没有属性 |

### 8.2 加载期（服务器启动，**读取时**校验）

**原则（2026-11-26 用户定）：服务器校验的是「自己读这份配置时需要什么」，
不是「这份配置符不符合一份通用规范」。** 两条推论：

1. **校验与读取在同一趟**：一行读进来就转成对象，转不动就是这一行的问题（带行号）。
   不设「先全读进内存、再另跑一遍校验」的第二阶段 —— 那要多一份遍历逻辑，
   而且报错会丢掉读取时才知道的上下文。
2. **只校验业务需要的东西**：id 能不能解析、枚举能不能映射、外键指向的对象在不在、
   `useType=None` 是不是却填了 `paramCount`。**不校验**「有没有多余键」「字段顺序对不对」
   「一共有多少列」这类与业务无关的完整性 —— 那是配置管理问题，不是启动问题。

| 检查 | 在哪做 | 为什么不在读侧做 |
|---|---|---|
| 类型 / 必填 / 枚举 / 未声明键 / 主键唯一 | **写侧**（§8.1 第 1~4 条） | 那里能定位到具体单元格，策划当场能改。读侧重复一遍的代价是「产物被手改过」变成服务起不来 |
| 产物完整性（是否被改过、是否旧工具生成） | **`manifest.jsonl` 的 sha256** | 一次哈希就能判；不需要每次启动把每条记录重验一遍 |
| 业务不变量（下表） | **消费方，读取时** | 只有消费方知道「这个字段对这个类型有没有意义」「这个外键运行期会不会被解引用」 |

读侧要判的业务规则（由消费方实现，**不进 `config-schema`**）：

| # | 检查 | 例子 |
|---|---|---|
| 7 | 删了父实体、子表残留（**孤儿行**） | 武将 999 已删，`heroSkill` 还有它的行 |
| 8 | 同一实体的所有子行**字段集合一致** | 某行只填了 hp 没填 atk，那一级 atk 就是 0 |
| 9 | 语义检查：外键指向的对象**已停用** | `paramThing` 指向的物品 `isUsing=false` |
| 10 | **填错列**：某类型不该有的字段被填了 | `useType=None` 却填了 `paramCount` |
| 11 | 变长集合**至少一项** | `ChooseBox` 的物品没有任何 `propChooseItem` 行 |
| 12 | 数值语义 | `paramCount > 0`、上限 > 0、比例在 `0..10000` |

第 7~12 条**为什么不在 `config-schema` 里**：它们随业务变化，而 `config-schema` 是写侧的
结构契约（读侧只用它的 `ConfigProblem` 形状）。把业务规则写进公共描述符，结果是「改一条业务规则要动所有人共用的文件」，
而且写侧会开始校验服务器根本不关心的东西。

**跨表规则落在哪（2026-11-27 建骨架，2026-11-30 拆成「通用框架 + 领域规则」）**：`mainserver` 的
`com.zyd.game.gameserver.config.jsonl.JsonlCrossTableChecks` 是通用框架 —— 在「整批表读完、还没安装」
这一步跑（`JsonlConfigInitial.loadAll`），失败则启动失败且**一张表都不装**。
规则由各领域的 `JsonlTableProvider#rules()` 声明（物品的在 `module.item.ItemIdOverlapRule`），
加一条规则 = 实现 `Rule` 并在对应 provider 里登记，不用改公共框架。

当前实际生效的只有一条：**同一 `ItemType` 下各来源表的定义 id 不重叠**。
它在今天的真实数据上**恒真**（currency→CURRENCY、stuff→PROP，类型不同），守的是
「同一个 PROP 由 `stuff` + `prop` + `piece` 共同提供」那一天 —— 那时 id 撞了会让
`JsonlItemCatalog` 静默取到另一张表的定义（上限/启停按错的那份算，两边数据看起来都正常）。

上表第 7、8、10 条（孤儿行、子行字段集合一致、`useType=None` 却填参数）
**还没有实现**，原因不是缺代码而是缺表：它们需要 `prop` / `conversion` /
`material_condition_scheme` 先迁进来。实现形状已定（`Rule` 接口），表迁入时照着加即可。

**失败语义**：读取时任一检查失败 = **启动失败**，一次报全所有坏行，每条都带
`表名 / 行号 / 字段 / 值 / 期望`（与 `ItemCatalogFile` 现有口径一致）。

## 9. 运营参数：两个写者，各自只有一个

> **2026-12-10 起**：本节描述的「base + override 两层」**已定退出**（`config_override` 删除、
> `config_param` 并入 `app_config`）。GM 可改的通用配置按 **ENV / BIZ 两类 Scope** 划分，
> 边界与生效方式见 **§9.3**。本节保留，是因为它还描述着当前实现。

「GM 网页只做临时改」是对的，但会引出**同一张表两个写者**的问题，混乱出在这里：

- 导出覆盖了 GM 的临时值 → 有人以为临时改动还在生效
- GM 的值盖住新导出 → 有人以为发版生效了，其实没生效
- 回滚时不知道该回到哪个值

### 9.1 两张表

```sql
-- 只由「导出流程」或「GM 一键发布」写；config_override 由 GM 独占写
CREATE TABLE config_param (
  Env VARCHAR(16), TableName VARCHAR(64), ParamKey VARCHAR(128),
  ParamValue TEXT, Version BIGINT,          -- 批次号（导出由人工给；GM 取 max(now, 现有最大+1)）
  UpdatedAt DATETIME,
  PRIMARY KEY (Env, TableName, ParamKey)
);

-- 只由 GM 写；有操作员、原因、写入时刻（2026-12-10 删掉 ExpireAt：覆盖长期生效）
CREATE TABLE config_override (
  Id BIGINT AUTO_INCREMENT PRIMARY KEY,
  Env VARCHAR(16), TableName VARCHAR(64), ParamKey VARCHAR(128), ParamValue TEXT,
  Operator VARCHAR(64), Reason VARCHAR(255),
  CreatedAt DATETIME, IsActive TINYINT
);
```

生效值 = `override ?? base`，读取时两条查询在内存合并
（`CommonConfigCache` 已是「读快照 + 失败保留旧值」，只多一次查询与一个 merge）。

> **状态（2026-12-10）**：这两张表**已定退出** —— `config_override` 应当删除
> （GM 直接改值即可，不需要「优先读覆盖」这一层），`config_param` 并入 `app_config` 的
> `Scope='BIZ'`。分类、边界与生效方式见 **§9.3**。本节保留为当前实现的记录。

### 9.2 五条硬规则（由工具强制，不靠自觉）

1. **`config_param` 的写者只有两条路径**：导出流程（离线生成 SQL）与 GM 的一键发布
   （2026-12-09 加入；每次在同一事务里写 `config_param_publish` 记录）。
   `config_override` 仍然只有 GM 一个写者 —— 两条路都**不碰**它。
2. **GM 只能改 schema 标了 `hotfix=true` 的键**，没标的返回 403 并说明「该键由导出管，需发版」。
3. **override 没有到期时刻**（2026-12-10 删）：写进去就一直生效，只有显式撤销才结束它；
   列表永远显示 `base 值 → 覆盖值 → 谁 / 为什么 / 已生效多久`。
   「临时覆盖」被删的理由：同一个键可能同时存在「还没到期的旧覆盖」与「刚写的新覆盖」，
   谁是当前值要靠时间判断，出事时第一反应是查时间而不是查人。
4. **发布时必须报告被遮蔽的键**：

```
本次发布改动 37 个键，其中 2 个当前被 GM 覆盖遮蔽（不会立即生效）：
  activity.openCost  base=100 → 200   被 override 遮蔽（张三，override=180，原因是 活动预热）
```

没有这一行，「我导了库怎么没生效」必然发生一次。

5. **只写变化行**：两条路径都只写值真的变了的键。整批重写会刷新所有 `UpdatedAtMs`，
   之后没人能从这张表看出「这批到底改了什么」。

### 9.3 GM 可改的「通用配置」分两类：ENV / BIZ（2026-12-10 定稿，**待实现**）

> 这一节是**决策与边界**，不是现状描述。落地进度见 §15 的清单；
> 表结构等实现时进 `db/schema/`（文档不写 DDL，避免与建表脚本漂移）。

先把三类配置分清，它们**不是**同一层东西：

| 层 | 例子 | 载体 | 怎么改 |
|---|---|---|---|
| **活动运行参数** | 活动 A 的 `OpenCost` / `MaxLevel` / `DropRate`（一活动可多张表、字段数各不同） | 一活动一张（或多张）**宽表** | GM「读表刷库」整表替换（`/api/gm/table-reload`） |
| **ENV：环境配置** | DEBUG 日志级别、慢查询阈值、指标采样率、运维探针开关 | `app_config`（`Scope='ENV'`） | GM 单键改 或 整表发布 |
| **BIZ：业务通用配置** | 活动开关、掉落/经验倍率、物品刷库间隔、邮件保留天数 | `app_config`（`Scope='BIZ'`） | 同上 |

**为什么 ENV 与 BIZ 放进同一张表、只用 `Scope` 区分**：两者结构完全一样，差别只在
「什么时候生效、要不要重启」。拆成两张表的唯一后果是多一个「这个键该放哪张」的判断点 ——
而那正是 `config_param` / `config_override` 并存时的病根（见 §9.1）。

#### 生效方式（这张表的两条读路径）

| Scope | 谁读 | 频率 | 改了怎么生效 |
|---|---|---|---|
| `ENV` | 进程启动期读一次 → 进不可变快照 | 启动 + 显式 reload | 标了 `RestartRequired=1` 的键：**重启才生效**，reload 时只打 WARN「已改但需重启」；标 0 的键走热更 |
| `BIZ` | `GameParamCache`（已有那条链路） | 30 秒周期 + GM 通知 | 周期内自动生效，或 GM 通知后立即 |

**`RestartRequired` 必须是表里的一列，不能靠代码猜**：`ENV` 类里「改了要重启」与
「改了立刻生效」混在一起，靠猜必然出现「点了保存以为生效了」。GM 页面要把它显示出来。

#### 硬边界：哪些项**不能**进 `app_config`

凡是「**连库之前就要用**」的配置项一律不进库 —— 库挂了连这些配置都读不到，而它们恰恰是用来应对故障的：

- 日志框架的初始级别、appender 目标
- JDBC 连接串 / 账号口令 / TLS 证书路径
- 连接池上限、连接超时、重试次数
- 端口、监听地址、线程数

这些仍在 `yaml` / `properties` / 启动参数里；GM 最多**只读展示**，不提供写入口。

> 「DEBUG 开关」是个特例，要单独说清：它属于 `ENV`。**热更桥已建（2026-12-11）**：
> `mainserver` 的 `EnvLogLevelBridge` + `Log4jLevelSetter` 在运营参数每次加载后读
> `ENV` 行，`GroupName` = logger 名（空 = 根）、`AppKey` = `log.level`、值为级别名，
> 经 `Configurator.setLevel(...)` 立即生效；标了 `RestartRequired=1` 的行不热更（只记 WARN），
> 非法级别名不静默降级（刷新期保留当前级别并记 WARN）。键的形状与边界见
> `EnvLogLevelBridge` 的类注释。

#### 类型校验：`ValueType` 必须在表里声明

`DEBUG=true` 被写成 `tru` 时，`Boolean.parseBoolean` 会**静默变成 false** ——
你以为开了、其实没开。所以每个键要有 `ValueType`（`STRING/INT/LONG/BOOL/ENUM/DURATION`），
写入时按它校验并拒绝；读到非法值时**启动失败并指名是哪个键**（不静默用默认值）。

#### 为什么不用「30 秒全表刷新」硬扛

现状是每 30 秒已经有两路配置刷新在跑（`ConfigCaches` 与 `ActivityConfigCaches`），
`app_config` 搭 `ActivityConfigCaches` 那一路 = **轮询次数 +0**。
全表也就几十到几百行（≈20 KB），30 秒一次对 MySQL 是小 SELECT（本机 0.1~0.5 ms）。

但两件事必须做：

1. **周期加 jitter（`30s ± 5s` 随机）**：否则同批部署的进程会在同一秒一起刷，形成尖峰；
2. **版本行轮询**（推荐）：`app_config_version(Env, Version, UpdatedAtMs)`，
   写侧在**同一事务**里 `Version = Version + 1`，读侧每 30 秒只查这**一行**，变了才拉全量。
   常态成本从「20 KB/30s」降到「1 行/30s」，并且**版本号成了排障依据**：
   GM 应答带 `configVersion=N`、游戏服 reload 后回报自己读到的版本号，对不上就是没刷到。

**为什么不纯事件驱动（只靠 GM 通知）**：通知会失败（逐台结论里就有 `failed`），
漏一台就是那台长期不一致；没有兜底轮询时这种不一致没有任何机制会自愈。

#### 与本文档其它章节的冲突说明

§9.1 / §9.2 描述的是**当前实现**（`config_param` + `config_override` 两层 + 遮蔽报告）。
本节定稿后，那两个表会**退出**（`config_override` 删除、`config_param` 并入 `app_config` 的
`Scope='BIZ'`），「遮蔽」这个概念随之消失 —— 这正是本节要消掉的那类问题。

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

## 11. 可视化导出（**已实现：`config-studio`，2026-11-27**）

| 方案 | 策划体验 | 代价 | 与仓库现状的契合 |
|---|---|---|---|
| **A. 本地 Web（Spring Boot + 静态页）** | 双击 bat → 浏览器 → 选工作簿 → 看校验/差异 → 点导出 | 1 个独立 jar，**复用 `gm` 已验证的 Boot 4.2 栈** | 最高 |
| B. JavaFX 桌面 | 双击 exe | jpackage 打包、每平台一份 | 新工具链 |
| C. Excel 插件（VBA） | Excel 里点按钮 | 跨工作簿校验做不了、宏安全限制 | 不推荐 |

选 A 的理由不是「它最好」，而是 `gm` 已经把依赖钉版本、fat jar、`PropertiesLauncher`、
fail-closed 配置这些坑踩过一遍，不需要再验证一次。

**实现时的两个偏离（2026-11-27，都是收窄而不是放宽）**：

1. **没有引入 Spring Boot**：三个端点用 JDK 自带 `com.sun.net.httpserver.HttpServer`。
   Boot 在这个规模上换来的是「多一个模块 + 一套版本治理」，而 `gm` 已经为那套治理付过代价。
   方案（本地 Web）没变，只是不吃那笔依赖账；
2. **没有做「只导改动」的自动推断**：一个 xlsx 一个导出单元，用户按工作簿勾选（可全选）。
   省的是「不碰没改过的工作簿」，而不是「跳过没变的 Sheet」——
   POI 必须打开工作簿才知道哪张 Sheet 变了，自动跳过省不到解析时间，只会让人以为它跳错了。

**界面库（2026-11-27；2026-12-24 安全升级；2026-12-29 产物移出仓库）**：**Vue 3.5.48 + Element Plus 2.14.10**（都是 MIT，已登记
`THIRD-PARTY-LICENSES.md` §3）。前端源码在 `tools/config-export/frontend/`（Vite + SFC），
**构建产物由 Maven 构建期生成到** `tools/config-export/target/generated-resources/studio/`（不进仓库）。

**为什么不引 CDN、产物不进仓库**：

| 约束 | 做法 |
|---|---|
| 使用方（策划）机器没有 node、也可能没有外网 | 构建机由 `frontend-maven-plugin` 生成产物，服务端按 classpath 直接吐 `index.html` + `assets/*`；使用方只拿发行包，不需要 node |
| `mvn install` 一条命令跑完 | 前端构建接入 Maven 生命周期：`generate-resources` 阶段装 node/npm → `npm install --prefer-offline`（依赖已就绪时约 1s，不重复下载）→ `npm run build`（构建机首次需能访问网络） |
| 「改了源码忘了构建」 | 构建期自动重建，不再存在产物过期问题；`StudioBundleTest` 校验产物进入 classpath 且与生成目录一致 |

**本地开发前端**：

```powershell
cd game-platform\tools\config-export\frontend
npm install        # 首次
npm run dev        # 开发模式；正式产物由 mvn 构建自动生成
```

**界面结构**：左栏「数据源 + 工作簿」，右栏「校验结果 / 导出差异」，组件用
`el-card` / `el-table` / `el-dialog` / `el-tag` / `el-empty`；错误行可点击复制
`Sheet!第N行`（Excel 的 Ctrl+G 只按单元格跳，所以不做「点开 Excel」）。

**目录与产物的规则（2026-11-27 用户定）**：

| 项 | 规则 | 为什么 |
|---|---|---|
| 描述符目录 | 页面里**点选**（服务端目录浏览，`GET /api/browse`），不是手填路径 | 手填路径的典型错误是拼错一层，而报错是「没有描述符」，看起来像工具坏了 |
| 产物目录 | **描述符根的同级 `common_conf`**（`game-platform/export` → `game-platform/common_conf`），页面只显示、不可编辑 | 产物目录与描述符根绑定；让人自由填最常见的后果是「导到别处，服务端读的还是旧目录」，两边都显示成功 |
| 为什么不是每个 owner 一个产物目录 | 服务端只读一个目录（`-Dcom.zyd.game.jsonlConfigDir`） | 产物分散到多个目录，部署时还得再合并一次，多一步就多一次漏拷 |
| 产物是否进仓库 | **进**（`game-platform/common_conf/`，与旧工程 `server/common_conf/` 对应） | 服务端读的就是这一份；Excel 仍是唯一真相 —— 产物是它的确定性输出（§12.1 第 12 条：重导一次逐字节相同） |

界面三要素的落地：

| 要素 | 落地 |
|---|---|
| 校验结果可定位 | 每条问题显示「Sheet / 行 / 列名 / 值」，点一行复制 `Sheet!第N行` |
| 只导改动 | 按工作簿勾选；导出后按 sha256 标出「已变 / 未变」 |
| 导出前看差异 | 导出后给「行数 旧→新 + 新增/删除行数」；**不做字段级 diff**（那会变成第二套 JSONL diff 工具） |

**入口**：`java -cp "<config-export 的 classpath>" com.zyd.game.config.export.ConfigStudioMain
--port=8765 --root=game-platform\export`（默认只监听 127.0.0.1；端口与 gm 的 17000 错开）。

**一键启动**：`game-platform\tools\config-export\start-config-studio.cmd`（自动定位 JDK 25+ 与 Maven、构建
`config-export` 后起服务；工程目录默认 `game-platform/export`，产物按规则推导为
`game-platform/common_conf/server`）。

**发行包**（2026-12-01）：`mvn -pl tools/config-export -am package` 产出
`tools/config-export/target/config-export-1.0.0-deploy.zip`（同目录还有 `-deploy/` 与 `.tar.gz`），
布局见 `tools/config-export/src/main/assembly/assembly.xml`，使用者说明见
`tools/config-export/src/main/dist/README.md`。包内 `bin/start-config-studio.cmd` 与源码树是
**同一份脚本**：靠 `bin\` 的同级有没有 `lib\` 判断走发行包还是源码树布局。

**目录记忆**（2026-11-30 用户定）：页面用下拉框保留最近用过的描述符目录（最多 10 个，
最近用的排最前，可移除），存在 `~/.config-studio/roots.json`，所以关掉服务再开不用重选。
端点：`GET /api/roots`、`POST /api/roots?path=`、`DELETE /api/roots?path=`；位置用 `--state=` 改。
用例：`ConfigStudioMainTest` 的「目录记忆」三条。

**多工作簿必须合成一份清单**：`ConfigExporter.exportAll` 把选中的工作簿产物全部写完后
**只写一份** `manifest.jsonl`，并保留「本次没重导、但目录里仍存在」的产物条目；
目录里被删掉的产物不会留在清单里（自愈）。否则加载期会报「清单里少一张表」。
用例：`ConfigExporterMultiTest` 5 条。

**明确不做**：页面里编辑数据、提交 git、发布到服、多用户并发、权限。
理由：通用化的「在线填表」做不出来 —— 一个功能跨多个 xlsx 时，
按业务单独设计填表页面才是对的做法（2026-11-27 用户定）。

## 12. 产物格式（D13 已定：JSONL）与嵌套载体（D14 已定）

### 12.1 D13（已定 2026-11-25）：服务端产物用 JSONL

**决定：服务端产物的每一行是一个独立的 JSON 对象（JSON Lines，扩展名 `.jsonl`）；
客户端产物仍是 JSON（数组或按 id 索引的对象，由客户端要求决定）。新工程不再产出 XML。**

理由按权重排：

1. **类型保真**——XML 属性全是字符串，实测 `prop.xml` 里 **1453 / 1458 行**带着字面量字符串
   `"null"`；布尔写成 `"0"` / `"1"`，消费方得自己猜。这正是旧描述符要写
   `expr:if(strcmp(${物品上限},'null')==0,...)` 的原因：模板在补类型系统的洞。
2. **与客户端同构**——客户端产物本来就是 JSON（`convertType="JSON"`，输出 `.json` / `.ts`），
   服务端用 JSONL 是**统一**，不是新增第二种格式。
3. **加字段只动需要的行**——XML 必须每行写全属性，加一个可选字段就要动全表。
4. **体积**——带类型并省略空值后比 XML 小 **16~25%**（全字段字符串化时反而大 8~9%，见下表）。
5. **工具**——gson 已在父 pom 固定版本（2.8.9），解析不需要新依赖。

代价与处置：

- **嵌套表达力弱** → 已由 D7 解决（每个子模块一个产物文件，嵌套只体现在外键）。
- **万一出现真正需要嵌套的表** → **该表单独保留 XML，加载器按表选择解析器**；
  **不允许同一张表同时产出两份**（那是两份真相，必然漂移）。
- 过渡期老服若仍要 XML：由老工程自己的工具产出，**新工具不做双写**。

#### 12.1.1 产物规范（不先定这 12 条，「导出成什么」就还是空的）

1. **编码与换行**：UTF-8 **无 BOM**，**LF**（`\n`）。CRLF 会让每次导出在 git 里显示全文件改动。
2. **一行一记录**，行内无前后空白；文件末尾恰好一个换行。
3. **键顺序**：固定为 schema 声明顺序，主键字段排最前。
4. **排序**：按主键**数值**升序（复合主键按声明顺序逐级比较）。不依赖字符串序——
   `"10" < "9"` 是字符串序，数值序才是策划看到的顺序。
5. **空值省略**：没有值的键**不写**，不写 `null`。三态（缺失 / 空串 / null）在配置里没有实际用途，
   而 XML 的 `"null"` 字面量正是三态没收敛的产物。
6. **数字**：整数不带小数点；小数用 `BigDecimal.toPlainString()`（避免 `1.0E7`）。
7. **布尔**：`true` / `false`，不写 `1` / `0`。
8. **字符串**：标准 JSON 转义，**不转义非 ASCII**（`forceAscii=false`）——
   否则中文全变成 `\uXXXX`，评审时不可读。
9. **字段名**：来自描述符的 `name`，原样保留大小写。
10. **文件名**：`<表名>.jsonl`，表名与 `export/README.md` 登记表一致。
11. **产物里不放元信息**：不放注释、不放版本号、**不放生成时间**——时间戳会让每次导出都产生 diff。
    版本与 hash 写进**单独的 manifest 文件**。
12. **确定性**：同一份 Excel 两次导出必须**逐字节相同**（判据：`sha256` 相等）。
    这是所有 diff 与 hash 校验的前提。

实测数据（`server/common_conf/material/prop.xml`，23 个字段的真实行）：

| 渲染方式 | 每条字节 | 相对 XML |
|---|---|---|
| XML `<Prop id="..." .../>` | 455 / 458 / 492 / 479 / 589 | 基准 |
| JSONL（字段全部字符串化） | 495 / 498 / 532 / 519 / 629 | **大 8~9%** |
| JSONL（带类型 + 省略空/null） | 340 / 363 / 397 / 384 / 494 | **小 16~25%** |

**更正**：早前口头说过「XML 体积是 JSON 的 3~10 倍」，对「一行一记录的 XML」**是错的**——
全字段时 JSONL 反而大 8~9%。JSONL 的收益来自「不必每行写空字段」，不来自括号更少。

支持 XML 的三条论据，以及它们为什么不改变结论：

| 论据 | 处置 |
|---|---|
| 嵌套是 XML 的强项 | 已由 D7 处置：每个子模块一个产物文件，嵌套只体现在外键；真有必须嵌套的表，该表单独留 XML |
| 已有 524 个 XML 产物 / 57.4 MB（`server/common_conf/`） | 新工程不读它们；老服若要 XML，由老工具产出，新工具**不双写** |
| XSD 校验能力 | 现状没人写 XSD，属潜在能力而非现有收益；JSON 侧同等能力是 JSON Schema，同样没人写 |

五个待答问题已经用上面的判断回答过，记录在此避免重复讨论：

- **老服 XML 消费方**：新工程不读老 XML；过渡期不双写。
- **嵌套表**：若某张表必须嵌套，JSONL 承载不了 → 该表单独留 XML（§12.4 仍需答清是哪几张表）。
- **一个文件多种记录类型**：不需要（D7：一个文件一张表）。
- **一行一记录 vs 一个 JSON 数组**：用 JSONL。数组的逗号与括号会让「增删一条」在 diff 里显示成两条改动。
- **产物给谁**：服务端 JSONL，客户端 JSON，同源同 schema。

### 12.2 三种候选格式的实测对比（物品 6 条真实记录）

| 格式 | 6 条总字节 | 每条 | 加一个可选字段 | 值里有逗号 |
|---|---|---|---|---|
| key=value（现状 `ItemCatalogFile`） | 210 B | 30 B | 只动需要的行 | **按逗号切分，会切坏** |
| TSV + 表头 | 339 B | 48 B | **全部行重写** | 制表符/换行会坏 |
| JSONL | 617 B | 103 B | 只动需要的行 | 标准转义 |

「值里有逗号」不是假设：实测 `prop.xml` 有 1 行 `description` 含 ASCII 逗号
（`可用于华容道中复活全体将灵,且额外恢复100%的怒气`），key=value 格式会把它切成非法字段。

`git diff --word-diff` 对 key=value **默认无效**（实测整行标记为替换，因为它按空白分词，
而一条记录内部没有空白）；需要 `--word-diff-regex='[A-Za-z0-9_.]+'` 才有意义。
TSV 因为制表符就是空白，默认 word-diff 即可逐字段高亮。

### 12.3 位置参数的固有缺陷（对 `ItemCatalogFile` 的评估）

现状格式 `<type>.<id>=<maxAmount>,<using>[,k=v...]`：

- **优点**：一条记录一行、无嵌套 → git 冲突块小、可手工解；重复键能报两处行号；未知键能报错。
- **缺点**：前两个字段是**位置参数**（`9999,true` 里第二位是 `using`），5000 行时没人能凭这行说出含义；
  没有单位、没有中文名；**不能承载自由文本**（按逗号切分）。
- 结论：它是**合格的机器格式**，不是合格的评审格式。

### 12.4 D14（已定 2026-11-25）：嵌套怎么处理

「嵌套」不是一个问题，是六种。只有第 3、4 种与扁平化真正冲突，其余是引用或普通一对多：

| # | 形态 | 例子（本仓库实测） | 处置 |
|---|---|---|---|
| 1 | 一对多，子行字段固定 | 武将 → 等级行 | 子表，一行一记录 |
| 2 | 子表还有子表（深链） | 武将 → 技能 → 技能等级 → 效果 | 子表，层数由基数决定 |
| 3 | **变长数组** | `conversion.xml`：同一结构 3 个子元素 × 2 批、**521 个** × 1 批 | **子表**（§1.2） |
| 4 | **异构子结构** | `prop.xml` 的 `useEffectParam`：按 `useType` 有 4 种文法 | **同行参数列** + 运行期 `switch`；变长部分再拆子表 |
| 5 | 引用（组合，不是包含） | 武将引用 skillId | 外键，不是嵌套 |
| 6 | 表达式 / 脚本串 | `Addition="addPtyByHeroSoulLevel(1520022,0,atkPct+0.25)"` | 原样字符串字段 |

**形态 4 的实测证据**（`server/common_conf/material/prop.xml`，1458 行）：

| `useType` | `useEffectParam` | 含义 | 行数 |
|---|---|---|---|
| `None` | `100012` | 一个 id | 576 |
| `One2Many` | `5023001:1` | id : 数量 | 572 |
| `ChooseBox` | `1460005:50,1460007:50,…` | 一组 id:数量（**变长**，样例 1~40 项） | 257 |
| `Recharge` | `9800001:1` | 商品 id : 数量 | 52 |
| `AllPurposeVoucher` | （空） | 无参数 | 1 |

处置：`None` / `One2Many` / `Recharge` 用同行列 `paramThing` + `paramCount`；
`ChooseBox` 用子表 `propChooseItem(prop, seq, thing, count)`。

**层数**：由数据基数决定，不由偏好决定。但**每超过 3 层，要在 `export/README.md` 写一句
「为什么不能再合并」**；没有这句理由的 4 层结构，通常是上一层的字段被误当成实体。

**两处的确认结果（2026-12-02 核对本仓库数据后）**：

- [x] **技能效果不需要第 4 层**（证据：`server/common_conf/material/hero/hero.xml`）。
  实际结构是三层：`Hero`（105 个）→ `HeroSkill`（按 `heroDefineId`，105 个）→
  `HeroSkillUnit`（1145 行，含 `skillId` + `skillLevel` + `battleSkillId`）。
  **效果不在武将配置里嵌套**：它是 `battleSkillId`（如 `351000102`）**引用**战斗侧的技能表 ——
  按 D14 的形态分类属**形态 5（引用/外键）**，不是「深链子表」。
  所以导出按三张表做：`hero` / `hero_skill`（按 heroDefineId 分组）/ `hero_skill_unit`；
  效果表由战斗侧自己的表提供，**不要**为了「看起来完整」在武将配置里再嵌一层。
- [ ] **战斗 AI 的 phase：本仓库没有这张表，暂时无法定**。
  核对过三处：`server/common_conf/battle/` 只有 `pve_battle.xml`（整份文件只有
  `root` / `Battle` / `Wave` 三种标签，是 battleId→waveId 的索引）与 `pve_battle_config.xml`
  （同样的索引表）；`server/common_conf/robot/robot.xml` 是**机器人武将生成**（权重表）；
  `pjc5-battleserver` 源码里没有 AI 相关类。
  所以「phase 有几种、每种几个参数」**不是代码问题、是缺输入**：需要产品/战斗策划提供
  那张表（或确认它在哪个工程里）。在此之前**不要**为它预设结构 —— 猜错的代价是
  导出侧与战斗侧各写一套 phase 语义。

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
