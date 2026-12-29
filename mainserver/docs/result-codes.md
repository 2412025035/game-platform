# mainserver 结果码登记表

> 一句话：本模块的业务结果码只有两处定义 —— `gameserver.constant.ResultConst`（28 个）与
> `gameserver.user.UserResultConst`（18 个），共 **46 个**；`id` 就是线上协议字段 `resultConst`。
> **2026-12-07 做过一次「删除 + 连续化重排」：id 变了，客户端必须同步**；被删的 61 个 id 见第五节，
> 恢复时用原 id 与原含义。管理通道另有一套 `AdminResultCode`（10 个），编号与业务结果码不共用。

## 一、总览

| 类                | 包                                                 | 数量 | 编号         | 用途                              |
|-------------------|----------------------------------------------------|-----:|--------------|-----------------------------------|
| `ResultConst`     | `com.zyd.game.gameserver.constant`                 |   28 | `1`、`17–43` | 通用 / 系统结果码；基类，可被继承 |
| `UserResultConst` | `com.zyd.game.gameserver.user`                     |   18 | `2020–2037`  | 登录、实名认证、会话类            |
| `AdminResultCode` | `com.zyd.game.engine.handler.admin`（engine 模块） |   10 | `1`、`11–19` | 管理命令（GM）执行结果，独立帧    |

三个类的关系：

- `UserResultConst extends ResultConst`，因此 `UserResultConst.SUCCESS` / `UserResultConst.PARAM_ERROR`
  这类写法解析到的是**基类**的常量（id 分别是 `1` / `20`），并不是新码。
- 重复 id 的检测表 `CACHE` 是基类的**静态**字段，所以子类与基类之间、子类与子类之间的 id 冲突
  同样会在类初始化时抛 `IllegalArgumentException`（`ResultConst.java` 的 `addToCache`）。
- `AdminResultCode` 是 `int` 常量而不是 `ResultConst` 实例：管理回包是另一种帧
  （`[4 字节结果码][4 字节长度][描述]`），字段语义与业务回包的 `resultConst` 不同。

## 二、通用结果码（`ResultConst`，`1` + `17–43`）

| id | 常量                   | 含义                               |
|---:|------------------------|------------------------------------|
|  1 | `SUCCESS`              | 成功                               |
| 17 | `NOT_ENOUGH`           | 数量不足                           |
| 18 | `DEFINE_NOT_EXIST`     | 定义不存在                         |
| 19 | `DEFINE_INCOMPLETE`    | 定义不完整                         |
| 20 | `PARAM_ERROR`          | 参数错误                           |
| 21 | `OFF_LINE`             | 用户不在线                         |
| 22 | `USER_NOT_EXIST`       | 不存在                             |
| 23 | `NOT_SATISFY`          | 不满足条件                         |
| 24 | `NOT_GAIN`             | 未获得                             |
| 25 | `DAILY_LIMIT`          | 每日上限                           |
| 26 | `HAVE_REMAIN_TIME`     | 还有剩余次数                       |
| 27 | `OUTDATED`             | 过期                               |
| 28 | `UNSUPPORT`            | 不支持                             |
| 29 | `LIMIT`                | 上限                               |
| 30 | `TIMES_LIMIT`          | 次数达到限制                       |
| 31 | `EXIST`                | 已经存在                           |
| 32 | `NOT_COOL_DOWN`        | CD中                               |
| 33 | `EXCEPTION`            | 出现异常                           |
| 34 | `ILLEGAL_STATE`        | 状态有误                           |
| 35 | `OWN_LIMIT`            | 已经达到拥有上限                   |
| 36 | `ILLEGAL_CMD`          | 不支持该命令                       |
| 37 | `ERROR`                | 错误                               |
| 38 | `SERVICE_UNAVAILABLE`  | 服务暂不可用，请稍候重试           |
| 39 | `UNKNOWN_ERROR`        | 发生了不可预知的错误，请喝口水歇歇 |
| 40 | `ZONE_NOT_EXIST`       | 服不存在                           |
| 41 | `REPEATED_SET`         | 重复设置                           |
| 42 | `ZONE_OPEN_DAYS_LIMIT` | 开服时间不满足条件                 |
| 43 | `TIME_OUT`             | 超时                               |

## 三、登录 / 实名 / 会话（`UserResultConst`，`2020–2037`）

|   id | 常量                          | 含义                            |
|-----:|-------------------------------|---------------------------------|
| 2020 | `ZONE_IS_FULL`                | 该服务器已爆满,请选择其他服务器 |
| 2021 | `ZONE_UNOPEN`                 | 未到开服时间                    |
| 2022 | `ZONE_IS_CLOSING`             | 服务器正在关闭                  |
| 2023 | `USER_IN_THE_LOGOUT`          | 用户正在登出中，请稍后重试      |
| 2024 | `LOGIN_BE_PREEMPTED`          | 被抢先登录，请重试              |
| 2025 | `LOGIN_OUT_DATE`              | 登录超时，请重试                |
| 2026 | `USER_FREEZE`                 | 用户被冻结                      |
| 2027 | `SESSION_WRONG`               | 会话有误                        |
| 2028 | `USER_NOT_EXISTS`             | 用户不存在                      |
| 2029 | `NAME_NOT_FORMAT`             | 姓名格式错误                    |
| 2030 | `ID_CARD_NOT_FORMAT`          | 身份证号码格式错误              |
| 2031 | `HAD_AUTH_ID_CARD`            | 用户已认证身份                  |
| 2032 | `ID_CARD_NOT_EXISTS`          | 身份证不存在                    |
| 2033 | `THIRD_SERVICE_POST_FAIL`     | 第三方服务请求失败              |
| 2034 | `NAME_OR_ID_CARD_ERROR`       | 姓名或身份证错误                |
| 2035 | `CLIENT_VERSION_IS_WRONG`     | 客户端版本错误                  |
| 2036 | `CAN_NOT_LOGIN`               | 服务器维护中，不支持登录        |
| 2037 | `USER_SESSION_ALREADY_REMOVE` | 用户会话已离线                  |

## 四、编号规则（2026-12-07 起）

| 区间            | 归属                                                      |
|-----------------|-----------------------------------------------------------|
| `1`             | 成功（唯一；各版本含义不变）                              |
| `17–1000`       | 通用 / 系统结果码（`ResultConst`；当前 `17–43`）          |
| `2020–3000`     | 登录 / 实名 / 会话（`UserResultConst`；当前 `2020–2037`） |
| `3001–100000`   | 未分配；玩法模块按 step=1000 申请                         |
| `600000–700000` | 保留给 MainServer                                         |

- **连续性判据**：`ResultConst` 的 id 是 `1` + `17–43`（新增接 `44`）；
  `UserResultConst` 是 `2020–2037`（新增接 `2038`）。中间不留空洞。
- **2026-12-07 重排**：删除了 61 个「有业务含义但全仓零调用点」的玩法结果码，
  保留的 46 个连续化。**新块只用此前从未分配过的 id 段**（`17–43`、`2020–2037`），
  所以任何一个 id 都不会跨版本表示两种意思；代价是**旧编号整体作废**，
  旧客户端/旧日志不能与新表混读，客户端必须同步。
- **历史文档里的旧编号**：`archive/module-docs/mainserver/engine-migration-step2.md` 等迁移记录里的
  `resultConst=119` / `resultConst=2003` 是**当时**的现场（旧编号），
  按旧表读，不要拿本表对照；当前编号以本文件与源码为准。
- 已移除的 id 不要复用（见第五节）。

## 五、已移除的 id（61 个，旧编号，禁止改作他用）

这些 id 原本是玩法模块的结果码，在本仓库**没有任何调用点**（2026-12-07 全仓 grep 实测）。
新表只用从未分配过的 id 段，所以下表中的 id **当前都未被占用**。 **不要把它们改作别的含义**：客户端只认数值，复用会让同一个
id 在不同版本里表示两种意思。
将来玩法模块恢复这些语义时，用**原 id 与原含义**。

|  id | 原常量                                       | 原含义                                 |
|----:|----------------------------------------------|----------------------------------------|
|  14 | `COIN_NOT_ENOUGH`                            | 铜钱不足                               |
|  15 | `GOLD_NOT_ENOUGH`                            | 元宝不足                               |
|  16 | `TIME_ERROR`                                 | 不在活动时间                           |
| 105 | `HAVE_GOT_BONUS`                             | 已经领取过奖励                         |
| 106 | `VIP_LEVEL_NOT_SATIFY`                       | VIP等级不满足条件                      |
| 110 | `MAJESTY_LEVEL_NOT_SATIFY`                   | 玩家等级不满足条件                     |
| 111 | `NOT_VIP`                                    | 不是VIP                                |
| 118 | `ARMY_LEVEL_NOT_SATIFY`                      | 军团等级不满足条件                     |
| 120 | `NOT_USING`                                  | 已下架                                 |
| 123 | `NO_JOIN_ARMY`                               | 没有加入军团                           |
| 125 | `FORBIDDEN_BY_ADDICTION`                     | 您已进入不健康游戏时间，无法使用该功能 |
| 126 | `FUNCARD_HAS_GOT`                            | 你已经领过该类礼包，无法再次领取       |
| 127 | `FUNCARD_HAS_USED`                           | 该兑换码已被使用过啦                   |
| 130 | `CHAT_CD_ING`                                | 您发言太快啦~喝口水休息休息吧~         |
| 131 | `OTHER_GOT_BONUS`                            | 其他人领取过奖励                       |
| 137 | `TARGET_IS_OFFLINE`                          | 对方不在线                             |
| 139 | `USER_FORBIDDEN_CHAT`                        | 用户被禁言                             |
| 143 | `BONUS_NOT_EXIST`                            | 奖励不存在                             |
| 144 | `BONUS_HAS_GAIN`                             | 已经领取过了奖励了，别贪心鸭           |
| 148 | `ANY_MATERIAL_REACH_NUM_LIMIT`               | 部分物品已到达上限                     |
| 149 | `NEIFU_NOT_OPEN`                             | 宫府开启后可使用                       |
| 150 | `CROSS_ZONE_MATCHING`                        | 天下势正在重新分配中，请主公耐心等候   |
| 151 | `RECHARGE_NOT_SATIFY`                        | 充值不满足条件                         |
| 200 | `HERO_DEFINE_NOT_EXIST`                      | 武将定义不存在                         |
| 201 | `CURRENCY_DEFINE_NOT_EXIST`                  | 基础货币定义不存在                     |
| 202 | `PROP_DEFINE_NOT_EXIST`                      | 道具定义不存在                         |
| 203 | `PERIOD_CLEAR_MATERIAL_DEFINE_NOT_EXIST`     | 时效重置物品定义不存在                 |
| 204 | `PIECE_DEFINE_NOT_EXIST`                     | 碎片物品定义不存在                     |
| 205 | `HANDBOOK_DEFINE_NOT_EXIST`                  | 图鉴定义不存在                         |
| 206 | `AUTO_RECOVER_DEFINE_NOT_EXIST`              | 自动恢复定义不存在                     |
| 207 | `PERIOD_MATERIAL_DEFINE_NOT_EXIST`           | 时效物品定义不存在                     |
| 208 | `EQUIP_DEFINE_NOT_EXIST`                     | 装备定义不存在                         |
| 209 | `HANG_UP_NOT_EXIST`                          | 挂机物品不存在                         |
| 299 | `SPECIAL_THING_DEFINE_NOT_EXIST`             | 特殊物品定义不存在                     |
| 300 | `AVATAR_NOT_EXIST`                           | 头像定义不存在                         |
| 301 | `AVATAR_FRAME_NOT_EXIST`                     | 头像框定义不存在                       |
| 302 | `TASK_POINT_DEFINE_NOT_EXIST`                | 任务点定义不存在                       |
| 303 | `PERIOD_CLEAR_MATERIAL_CLEAR_TIME_IS_EXPIRE` | 物品不在可获得时间内                   |
| 305 | `TITLE_NOT_EXIST`                            | 称号定义不存在                         |
| 306 | `LIMITED_TIME_PROP_NOT_EXIST`                | 限时道具不存在                         |
| 307 | `PLAYER_IMAGE_NOT_EXIST`                     | 玩家形象定义不存在                     |
| 308 | `STUFF_DEFINE_NOT_EXIST`                     | 材料定义不存在                         |
| 309 | `BADGE_DEFINE_NOT_EXIST`                     | 徽章定义不存在                         |
| 310 | `HORSE_DEFINE_NOT_EXIST`                     | 战马定义不存在                         |
| 311 | `CHAT_BUBBLE_DEFINE_NOT_EXIST`               | 聊天气泡定义不存在                     |
| 312 | `NOT_REWARD`                                 | 没有可领取奖励                         |
| 313 | `JIU_DEFINE_NOT_EXIST`                       | 酒定义不存在                           |
| 314 | `FASHION_NOT_EXIST`                          | 时装定义不存在                         |
| 315 | `LEGENDARY_WEAPON_NOT_EXIST`                 | 神兵定义不存在                         |
| 316 | `SKIN_NOT_EXIST`                             | 皮肤定义不存在                         |
| 317 | `SOUL_JADE_NOT_EXIST`                        | 魂玉不存在                             |
| 318 | `SPECIAL_THING_NOT_EXIST`                    | 特殊物品不存在                         |
| 319 | `BIOGRAPHY_NOT_EXIST`                        | 列传不存在                             |
| 321 | `FU_WEN_NOT_EXIST`                           | 符文不存在                             |
| 322 | `TREASURE_NOT_EXIST`                         | 珍宝不存在                             |
| 323 | `NEW_JX_NOT_EXIST`                           | 将星不存在                             |
| 324 | `PENDANT_NOT_EXIST`                          | 挂件不存在                             |
| 325 | `JX_NOT_LEVEL_UP`                            | 将星未升级                             |
| 326 | `JX_RESET_CD`                                | 将星重置CD                             |
| 327 | `LING_YU_DEFINE_NOT_EXISTS`                  | 灵玉定义不存在                         |
| 329 | `NOT_IN_ALLIANCE`                            | 不在军盟                               |

## 六、使用约定（从源码 javadoc 提炼，都是线上契约）

1. **`id` 就是协议**：`ResultConst.getId()` 的值写进 PB 字段 `resultConst`
   （`putResultConstToMessage` 直接 `putInt("resultConst", getId())`）。改 id = 改协议，
   客户端会走错分支。除整批重排（需客户端同步）外，只能新增。
2. **重复 id 在类初始化时就炸**：带 `addToCache=true` 的常量在构造时登记，
   撞 id 抛 `IllegalArgumentException`（消息里带 id 与两个类名）。这是挡「复制粘贴忘改 id」的，
   不是可选项。
3. **`SUCCESS` 不登记进 `CACHE`**（`new ResultConst(1, false)`）：它是「没有错误」的哨兵，
   判定一律比 id，不需要按 id 反查实例。
4. **比较用 `getId()` / `isSuccess()` / `isUnsuccess()`，不要用 `==`**：
   `wrap(Integer)` 每次新建实例且不进表，`wrap(1) != SUCCESS`。常量本身是单例，可以 `==`。
5. **结果码集合是编译期常量**：不要加运行期新增/替换入口；运行期新增意味着协议在变。
6. **含义写在 `@ConstComment` 上**：新增常量必须带注解，否则本表与客户端文案都会缺一条。
7. **新增位置**：`ResultConst` 从 `44` 起、`UserResultConst` 从 `2038` 起，保持连续。

## 七、实名核验的内部枚举 `ValidateResult`（不是线上码）

`gameserver.user.idcard.ValidateResult` 是核验器的内部结果（8 个值），
`UserHandler.handleIdCardAuth` 再把它映射成 `UserResultConst`：

| `ValidateResult`                 | 映射到的结果码                 | 是否可缓存 |
|----------------------------------|--------------------------------|------------|
| `ID_CARD_CORRECT`                | 成功（`SUCCESS` + `isAdult`）  | 是         |
| `NAME_OR_ID_CARD_ERROR`          | `2034 NAME_OR_ID_CARD_ERROR`   | 是         |
| `ID_CARD_NOT_EXISTS`             | `2032 ID_CARD_NOT_EXISTS`      | 是         |
| `PARAM_ERROR`                    | `20 PARAM_ERROR`               | 否         |
| `THIRD_SERVICE_POST_FAIL`        | `2033 THIRD_SERVICE_POST_FAIL` | 否         |
| `ID_CARD_VALIDATE_EXCEPTION`     | `33 EXCEPTION`                 | 否         |
| `UN_DEFINE_THIRD_SERVICE_RESULT` | `2033 THIRD_SERVICE_POST_FAIL` | 否         |
| `VALIDATOR_INNER_ERROR`          | `33 EXCEPTION`                 | 否         |

**2026-12-07 修复的失败开放缺陷**：此前 `handleIdCardAuth` 用五个并列的 `if` 做映射，
漏了上面两行，取值不匹配任何分支时会继续执行 `AccountDAO.insertIdCard(...)` 并当作核验通过。
触发条件：`USE_ID_CARD_VALIDATOR` 为 true（默认就是 true）且 `IdCardValidatorURL` 缺失/非法，
或第三方返回非预期结构 —— 后果是没真正核验却写入身份证、并可能按成年处理。
现在改成「只有 `ID_CARD_CORRECT` 放行」：`UserHandler.isValidatePassed` 判定、
`UserHandler.toFailureResult` 映射，`switch` 的 `default` 兜底回 `EXCEPTION`，
将来新增 `ValidateResult` 取值也不会落进成功路径。
守卫用例 `UserHandlerIdCardResultMappingTest`（5 项）覆盖逐值映射与调用点结构；
敏感性验证：把两个分支改回 `SUCCESS` → 2 项红；把调用点改回逐值 `if` 链 → 结构守卫红。

## 八、管理通道 `AdminResultCode`（独立编号）

定义在 `game-platform/engine/src/main/java/com/zyd/game/engine/handler/admin/AdminResultCode.java`，
mainserver 的 `admin` 包与 `compat/AdminSupport` 使用。**与业务 `ResultConst` 不是同一套**，
不要拿 `ResultConst.SUCCESS` 去回管理命令。

| 值 | 常量              | 含义          |
|---:|-------------------|---------------|
|  1 | `SUCCESS`         | 成功          |
| 11 | `UNACCESSIBLE_IP` | 不被允许的 IP |
| 12 | `USER_NOT_EXIST`  | 用户不存在    |
| 13 | `WRONG_PASSWORD`  | 密码不正确    |
| 14 | `UNKNOWN_CMD`     | 未知命令      |
| 15 | `UNSUPPORTED`     | 不支持        |
| 16 | `WRONG_ARGUMENTS` | 参数有误      |
| 17 | `EXECUTE_FAIL`    | 执行失败      |
| 18 | `EXECUTE_ERROR`   | 执行错误      |
| 19 | `EXCEPTION`       | 异常          |

## 九、本模块实际引用的码

`grep 'ResultConst\.'` 的实测结果（`src/main`，已排除注释）：`PARAM_ERROR`(9)、`EXCEPTION`(8)、
`SUCCESS`(7)、`ZONE_IS_CLOSING`(5)、`SESSION_WRONG`(2)、`THIRD_SERVICE_POST_FAIL`(2)、
`CAN_NOT_LOGIN`(2)，其余各 1 次：`NAME_NOT_FORMAT`、`HAD_AUTH_ID_CARD`、`USER_NOT_EXISTS`、
`ID_CARD_NOT_EXISTS`、`LOGIN_OUT_DATE`、`CLIENT_VERSION_IS_WRONG`、`ZONE_UNOPEN`、
`ZONE_IS_FULL`、`USER_FREEZE`、`ILLEGAL_CMD`、`NAME_OR_ID_CARD_ERROR`、
`USER_SESSION_ALREADY_REMOVE`、`LOGIN_BE_PREEMPTED`、`ID_CARD_NOT_FORMAT`，共 **21 个（49 处）**。

也就是说：**剩下的通用码（`NOT_ENOUGH`、`LIMIT`、`TIME_OUT` 等）目前也没有调用点**，
但它们是基础设施层的结果码词汇，保留；玩法专属码已按第五节删除。

## 十、维护清单

- 新增结果码：`ResultConst` 接 `44`、`UserResultConst` 接 `2038` → 写 `@ConstComment`
  → 在本表加一行 → 编译一次（重复 id 会在类初始化/用例启动时抛，编译本身不报）。
- 改实名核验的结果映射：跑 `UserHandlerIdCardResultMappingTest`（5 项，含调用点结构守卫）。
- 禁止：改已有 id（整批重排除外，且必须同步客户端）、复用第五节的 id、把 `ValidateResult`
  当线上码发给客户端。
- 本表的复核方式（按源码重新抽取，46 条应完全一致）：

```powershell
Get-ChildItem G:\c5001D_JDK21\game-platform\mainserver\src\main\java -Recurse -Filter *ResultConst.java |
  ForEach-Object {
    $file = $_.Name
    $t = [System.Text.Encoding]::UTF8.GetString([IO.File]::ReadAllBytes($_.FullName))
    [regex]::Matches($t, '@ConstComment\("(?<c>[^"]*)"\)\s*(?://[^\r\n]*\r?\n\s*)*public static final \w+ (?<n>\w+)\s*=\s*new \w+\((?<i>\d+)') |
      ForEach-Object { "{0}`t{1}`t{2}`t{3}" -f $_.Groups['i'].Value, $_.Groups['n'].Value, $_.Groups['c'].Value, $file }
  }
```

## 十一、房间框架错误码（`RoomResultConst`，独立命名空间）

> **2026-12-26 登记（设计 §12 要求的同步项）**。定义在 `misc` 模块的
> `com.zyd.game.misc.room.core.RoomResultConst`（不在本模块，也不继承 `ResultConst`），
> 通过 `2_200 RoomErrorNotify.resultConst` 与 `3_200 DdzErrorNotify.resultConst` 下发；
> 与第二～四节的业务结果码**编号各自独立**，不要混入 `ResultConst` 的 `CACHE`。

| id | 常量               | 含义                                                   |
|---:|--------------------|--------------------------------------------------------|
|  1 | `ROOM_NOT_FOUND`   | 房间不存在或已解散                                     |
|  2 | `ROOM_FULL`        | 房间已满                                               |
|  3 | `GAME_IN_PROGRESS` | 对局进行中，不能加入                                   |
|  4 | `NOT_IN_ROOM`      | 不在房间内                                             |
|  5 | `ILLEGAL_PHASE`    | 当前阶段不允许该操作                                   |
|  6 | `NOT_YOUR_SEAT`    | 该座位不是你的                                         |
|  7 | `ROOM_BUSY`        | 房间忙（actor mailbox 满 / 运行时未就绪 / 执行器拒绝） |
|  8 | `GAME_REJECTED`    | 游戏规则拒绝（具体原因见 `resultMsg` / 游戏专属错误）  |
|  9 | `INTERNAL`         | 内部错误                                               |

`2_x` 请求行（`CreateRoomResp` 等）的 `resultConst` 也复用这张表的 `0`（成功）与上述值；
新增房间错误码只能向后追加，不复用已发布 id。