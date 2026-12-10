package com.zyd.game.gameserver.constant;

/**
 * 用户属性的类型申明。
 *
 * <p>属性对象一旦被设置，将一直存在，直至以下情况会被移除：
 * <ul>
 *   <li>手动移除；</li>
 *   <li>用户退出，并且 <code>autoRemoveWhileLogout</code> 为 <code>true</code>，按属性类型申明顺序倒序移除；
 *       此时如果属性对象实现了 <code>UserLogoutListerner</code> 接口，将调用其 <code>onUserLogout</code> 方法；
 *       此时如果属性对象实现了 <code>AutoCloseable</code> 接口，将调用其 <code>close</code> 方法；</li>
 *   <li>用户对象被调用 <code>finalize</code> 方法时，按属性类型申明顺序倒序移除；
 *       此时如果属性对象实现了 <code>AutoCloseable</code> 接口，将调用其 <code>close</code> 方法。</li>
 * </ul>
 */
public enum UserPropKey {

    // ========== 基本功能 ==========
    /**
     * 正在构建集合，内部使用
     */
    PROP_BUILD_SET,
    /**
     * 用户级别的ID生成器
     */
    USER_ID_GEN,
    /**
     * 用户登录记录
     */
    USER_LOGIN_RECORD,
    /**
     * 用户基本信息
     */
    USER_DATA(true),
    /**
     * 用户在线记录
     */
    USER_ONLINE_RECORD,
    /**
     * ThingService锁
     */
    LOCK_FOR_THING_SERVICE,
    /**
     * 用户Thing变化信息
     */
    USER_THING_CHANGE_INFOS,
    /**
     * 用户状态
     */
    USER_PLAY_STATES,
    /**
     * 战斗
     */
    BATTLE,

    // ========== 业务功能 ==========
    /**
     * 物品
     */
    MATERIAL_DAO_MAP,
    MATERIAL_BACKPACK_DAO,
    /**
     * 时效重置物品
     */
    PERIOD_CLEAR_MATERIAL_DAO(true),
    PERIOD_CLEAR_MATERIAL_CHECKER(true),
    /**
     * 时效物品
     */
    PERIOD_MATERIAL_DAO(true),
    /**
     * 版本管理
     */
    VERSION_CONTROL,
    /**
     * 武将
     */
    HERO_DAO,
    /**
     * 机器人武将
     */
    ROBOT_HERO_DAO,
    /**
     * 武将队伍上阵信息
     */
    HT_BATTLE_POSITION_DAO,
    /**
     * 武将队伍偏将信息
     */
    HT_DEPUTY_POSITION_DAO,
    /**
     * 武将队伍神器信息
     */
    HT_ARTIFACT_DAO,
    /**
     * 武将队伍庇佑信息
     */
    HT_BLESS_HERO_POSITION_DAO,
    /**
     * 武将队伍
     */
    HERO_TEAM_DAO,
    /**
     * 武将队伍
     */
    HERO_TEAM,
    /**
     * 队伍战斗单位
     */
    BATTLE_UNIT_FACTORY,
    /**
     * 主公
     */
    MAJESTY(true),
    /**
     * 主公昨天快照
     */
    MAJESTY_YESTERDAY_SNAPSHOT,
    /**
     * 玩家图鉴信息
     */
    USER_HANDBOOK(true),
    /**
     * 主线副本
     */
    MAIN_FB,
    /**
     * 主线副本进度排行
     **/
    MAIN_FB_PROGRESS_RANK(true),
    /**
     * 试练塔
     */
    ENDLESS_TOWER,
    /**
     * 商店
     */
    REFRESHABLE_SHOP,
    /**
     * 挂机
     */
    HANG_UP(UserPropKey.GOOD_FOR_TEST),
    /**
     * 远征
     */
    EXPEDITION_INFO,
    /**
     * 远征等级信息
     */
    EXPEDITION_LEVEL(true),
    /**
     * 玩家持有的全服邮件
     */
    GAME_MAIL(true),
    /**
     * 邮件
     */
    MAIL(true),
    /**
     * 竞技场
     */
    ARENA(true),
    /**
     * 好友
     **/
    BUDDY(true),
    /**
     * 任务
     **/
    TASK,
    /**
     * 武将转置
     **/
    HERO_TRANSPOSE,
    /**
     * 摇钱树
     **/
    CASH_COW,
    /**
     * 日常副本
     **/
    DAILY_FB(true),
    /**
     * 战神殿
     **/
    WAR_PALACE,
    /**
     * 排行榜
     **/
    RANK,
    /**
     * 迷宫
     **/
    MAZE,
    /**
     * 迷宫DAO
     **/
    MAZE_DAO,
    /**
     * VIP
     **/
    VIP,
    /**
     * VIP充值
     **/
    RECHARGE,
    /**
     * VIP单次充值日志
     **/
    VIP_RECHARGE_SINGLE_LOG,
    /**
     * 神器
     **/
    ARTIFACT,
    /**
     * 神坛
     **/
    ALTAR,
    /**
     * 军团
     */
    ARMY(true),
    /**
     * 军团活跃
     */
    ARMY_ACTIVE_POINT,
    /**
     * 军团捐献
     */
    ARMY_CONTRIBUTION(true),
    /**
     * 军团技能
     **/
    ARMY_SKILL,
    /**
     * 军团内政
     **/
    ARMY_INTERNAL_AFFAIR(true),
    /**
     * 新手引导
     **/
    NEWBEE_GUIDE,
    /**
     * 桃园结义
     **/
    PEACH_GARDEN,
    /**
     * 桃园祝福
     **/
    PEACH_GARDEN_BLESSING,
    /***玩家的游戏配置***/
    GAME_OPTION,
    /***星灵点***/
    ARTIFACT_ROLE_THING,
    /***历史最高战力***/
    TOP_BATTLE_ABILITY,
    /***高阶竞技场***/
    HIGH_ARENA(true),
    /***世界等级***/
    WORLD_LEVEL,
    /***职业养成***/
    PROFESSION(true),
    /***武将图鉴羁绊***/
    HB_INDENTURE(true),
    /**
     * 巅峰竞技场
     **/
    TOP_ARENA(true),
    /**
     * 巅峰演武场是否需要推送信息
     */
    TOP_ARENA_NEED_NOTIFY(true),
    /**
     * 巅峰演武场调度线程
     */
    TOP_ARENA_SCHEDULER(),
    /**
     * 财源问签
     **/
    CYWQ(true),
    /**
     * 成长基金
     **/
    GROWTH_FUND(true),
    /**
     * 军团boss
     **/
    ARMY_BOSS(true),
    /**
     * 战令
     **/
    BATTLE_PASS,
    /**
     * 红点
     **/
    RED_POINT(true),
    /**
     * 抽卡
     **/
    LOTTERY(true),
    /**
     * 外援武将
     **/
    SHARED_HERO(true),
    /**
     * 羁绊
     **/
    INDENTURE(),
    /**
     * 直购礼包DAO
     **/
    GIFT_PACK_DAO(true),
    /**
     * 过关斩将
     */
    GGZJ(true),
    /**
     * 翻牌
     */
    FAN_PAI(true),
    /**
     * 觅宝
     */
    MI_BAO(true),
    /**
     * 混沌天牢
     */
    HDTL(),
    /**
     * 混沌天牢挑战次数
     */
    HDTL_BATTLE_TIMES(),
    /**
     * 每日储值
     */
    DAILY_RECHARGE(true),
    /**
     * 锦囊
     */
    JIN_NAN(true),
    /**
     * 命格连携
     */
    LIAN_XIE(),
    /**
     * 兵法
     */
    BING_FA(true),
    /**
     * 军师
     */
    JUN_SHI(true),
    /**
     * 虎牢关
     */
    HLG(),
    /**
     * 内府
     */
    NEI_FU(true),
    /**
     * 军团bossv2
     */
    ARMY_BOSS_V2(),
    /**
     * 军团bossv2挑战次数
     */
    ARMY_BOSS_V2_BATTLE_TIMES(),
    /**
     * 军团建设记录
     */
    ARMY_CONTRIBUTION_LOG(true),
    /**
     * 武学
     */
    WU_XUE(true),
    /**
     * 绝学
     */
    JUE_XUE(true),
    /**
     * 酒坛
     */
    JIU_TAN(true),
    /**
     * 酒楼
     */
    JIU_LOU(true),
    /**
     * 杀手
     */
    KILLER(),
    /**
     * 战斗分享
     */
    Battle_SHARE(),
    /**
     * 拥有过的武将
     */
    OWNED_HERO(),
    /**
     * 赤壁之战
     */
    CBZZ(),
    /**
     * 驯马术
     */
    XUN_MA(),
    /**
     * 赤壁之战记录
     */
    CBZZ_RECORD(true),
    /**
     * 赤壁之战记录
     */
    CBZZ_REMAIN_TIMES(true),
    /**
     * 赤壁之战记录
     */
    CBZZ_BONUS_TIMES(true),
    /**
     * 酒配方使用次数
     */
    JIU_FORMULA_TIMES(true),
    /**
     * 跨服赛A
     */
    MATCH_A(true),
    /**
     * 跨服赛A后台任务
     */
    MATCH_A_SCHEDULE(),
    /**
     * 弹出礼包
     */
    POP_UP(true),
    /**
     * 新服试炼
     */
    NEw_ZONE_TRIAL,
    /**
     * 业务开放
     */
    BUSINESS,
    /**
     * 贵族礼包
     */
    NOBLE_BAG,
    /**
     * 每日已经开放的活动
     */
    DAILY_OPENED_ACTIVITY(true),
    /**
     * 周基金
     */
    ACTIVITY_WEEKLY_FUND,
    /**
     * 月基金
     */
    ACTIVITY_MONTH_FUND(true),
    /**
     * 活动代币转换
     */
    ACTIVITY_TOKEN,
    /**
     * 签到活动
     */
    ACTIVITY_SING,
    /**
     * 武将试用活动
     */
    ACTIVITY_TRIAL_HERO,
    /**
     * 将灵列传
     */
    ACTIVITY_HERO_BIOGRAPHY,
    /**
     * 玩家快照
     */
    SNAPSHOT,
    /**
     * 玩家魂玉快照
     */
    SOUL_JADE_SNAPSHOT,
    /**
     * 玩家部分养成
     */
    DEVELOP_SNAPSHOT,
    /**
     * 玩家前五养成
     */
    TOP_5_FULL_DEVELOP,
    /**
     * 军团远征
     */
    ARMY_EXPEDITION(true),
    /**
     * 军争试炼
     */
    ACTIVITY_MILITARY_STRUGGLE,
    /**
     * 抽卡-心愿单
     */
    LOTTERY_WISH_LIST,
    /**
     * 兵法
     */
    WAR_CRAFT,
    /**
     * 军团战
     */
    ARMY_WAR,
    /**
     * 军团战挂机
     */
    ARMY_WAR_HANG_UP(true),
    /**
     * 武将援助
     */
    ASSISTANT_HERO(true),
    /**
     * 神兵套装
     */
    LEGENDARY_WEAPON_SUIT(),
    /**
     * 神兵任务进度
     */
    LEGENDARY_WEAPON_TASK_PROGRESS(),
    /**
     * 跨服赛B
     */
    MATCH_B(true),
    /**
     * 巅峰演武场调度线程
     */
    MATCH_B_SCHEDULER(),
    /**
     * 开服BOSS
     */
    NEW_ZONE_BOSS(),
    /**
     * 抽奖活动
     */
    LOTTERY_ACTIVITY(),
    /**
     * 官渡之战
     **/
    GDZZ(),
    GDZZ_BATTLE_INFO(),
    GDZZ_LOG(),
    GDZZ_SKILLIDVALUE(),
    /**
     * 魂玉
     */
    SOUL_JADE(true),
    /**
     * 一骑当先
     */
    YJDX(),
    ARMY_PERSONAL_RED_PACKAGE(true),
    /**
     * 三英对战
     */
    TEAM3V3(true),
    /**
     * 心愿召唤
     */
    WISH_LOTTERY_ACTIVITY(true),
    /**
     * vip赠礼
     */
    VIP_GIFT(true),
    /**
     * 首充赠礼
     */
    FIRST_RECHARGE_BAG,
    /**
     * 激战宝箱
     */
    BATTLE_BOX(true),
    /**
     * 疯狂十抽
     */
    CRAZY_LOTTERY,
    /**
     * 抽卡
     */
    LOTTERY_TOTAL_TIMES,
    /**
     * 活动时间
     */
    ACTIVITY_TIME,
    ACTIVITY_TIME_COUNTER,
    /**
     * 武将快照
     */
    HERO_SNAPSHOT,

    /**
     * 宴请百宾个人信息
     */
    ACTIVITY_GRAND_BANQUET,

    /**
     * 活动简要信息
     */
    ACTIVITY_SIMPLE_INFO_CACHE,
    /**
     * 聊天
     */
    USER_CHAT(true),
    /**
     * 挂机
     */
    HANG_UP_V2,
    /**
     * db计数器
     */
    USER_DB_COUNTER(false),
    /**
     * 抽卡累计奖励
     */
    LOTTERY_CUMULATIVE_REWARD,
    /**
     * 武将养成活动
     */
    ACTIVITY_GROW_UP(true),
    /**
     * 上古遗迹
     */
    SGYJ(true),
    /**
     * 活动商店
     */
    ACTIVITY_SHOP,
    /**
     * 列传
     */
    LZ(true),
    /**
     * 征战礼包
     */
    CONQUEST_GIFT_PACK(),
    /**
     * 天梯赛
     */
    LADDER_MATCH(true),
    /**
     * 武将属性收集
     */
    UNIT_PROPERTY_COLLECT(false),
    /**
     * 灵脉矿洞
     */
    MINE_CAVE(true),
    /**
     * 升星录
     */
    HERO_STAR_RECORD,
    /**
     * 养成抽卡
     */
    DEV_LOTTERY(true),
    /**
     * 命格精炼
     */
    MING_GE_REFINE(true),
    /**
     * 等级礼包
     **/
    LEVEL_GIFT_PACK(true),
    /**
     * 元宝转盘, 大奖
     */
    YUAN_BAO_ZHUAN_PAN_BIG_PRIZE(true),
    /**
     * 天赋
     */
    TAlENT,
    /**
     * 虎牢关多人
     */
    HLG_MULTI(),
    /**
     * 新服直购礼包
     */
    NEW_ZONE_GIFT_PACK(true),
    /**
     * 天赋查看记录
     */
    USER_HERO_TALENT_RECORD,
    /**
     * 专武
     */
    JX,
    /**
     * 珍宝抽奖
     */
    TREASURE_LOTTERY,
    /**
     * 装备槽位
     */
    USER_EQUIP_SLOT,
    /**
     * 快速挑战
     */
    FAST_CHALLENGE,
    /**
     * 命格直购礼包
     */
    MING_GE_GIFT_PACK(true),
    /**
     * 养成直购礼包
     */
    DEVELOP_GIFT_PACK(true),
    /**
     * 军团争霸
     */
    ARMY_BOSS_COMPETITION,
    /**
     * 武将槽位
     */
    HERO_SLOT,
    /**
     * 天命宝库
     */
    TIAN_MING_BAO_KU,
    /**
     * 购买了的商品信息
     */
    USER_BUY_GOODS,
    /**
     * 神魔
     */
    DEIFY,
    /**
     * 神魔副本
     */
    SHEN_MO_FB,
    /**
     * 神魔特权
     */
    USER_SHEN_MO_PRIVILEGE,
    /**
     * 神魔争霸
     */
    JZZB,
    /**
     * 冲榜
     */
    CHONG_BANG,
    /**
     * 跨服争霸淘汰赛
     */
    USER_TOP_MATCH_TRAIL_INFO,
    /**
     * 递进礼包
     */
    DI_JIN_LI_BAO,
    /**
     * 新传记
     */
    NEW_ZJ,
    /**
     * 新贵族礼包
     */
    NEW_NOBLE_BAG,
    /**
     * 小程序广告
     */
    MINI_GAME_AD,
    /**
     * 星图
     */
    USER_STAR_CHART,
    /**
     * 坐骑
     */
    USER_MOUNT_INFO,
    /**
     * 零元购
     */
    ZERO_DOLLAR_PURCHASE,
    /**
     * 禁地试炼
     */
    JDSL,
    /**
     * 烧烤盛宴
     */
    BARBECUE_FEAST,
    /**
     * 锦鲤送福
     */
    JIN_LI(true),
    /**
     * 大掌柜
     */
    HEAD_SHOP_KEEPER,
    /**
     * 物品数据修复
     */
    FIX_MATERIAL(true),
    /** 秘境星宫 */
    MJXG,
    /**
     * 山河秘境
     */
    MOUNTAINS_RIVERS(true),
    /**
     * 山河秘境挂机信息
     */
    MOUNTAINS_RIVERS_HANG_UP(true),
    /**
     * 夺宝活动
     */
    UserTreasureHunt,

    /**
     * 武道争锋
     */
    WUDAO_ARENA,
    /**
     * 武将共鸣大师
     */
    UserHeroResonanceMaster,

    /**
     * 心愿抽奖V2
     */
    WISH_LOTTERY_V2,
    /**
     * 集市兑换
     */
    MARKET,
    /**
     * Up抽奖
     */
    UP_LOTTERY,

    /**
     * Up抽奖，保底信息
     */
    UP_LOTTERY_GUARANTEED,
    /**
     * 命格图鉴
     */
    MING_GE_TU_JIAN,
    /**
     * 灵玉
     */
    LINGYU,
    /**
     * 熔炉
     */
    FURNACE(true),
    /**
     * 疯狂X抽
     */
    CRAZY_X_LOTTERY(true),
    /**
     * 军团试炼
     */
    ARMY_TRAIL,
    /**
     * 英雄公共资源
     */
    HERO_PUBLIC_RESOURCES(true),
    /**
     * 英雄公共资源
     */
    HERO_PUBLIC_RESOURCES_DAO,
    /**
     * 命格宫殿挂机信息DAO
     */
    MING_GE_PALACE_DAO,

    /**
     * 命格宫殿信息
     */
    MING_GE_PALACE_INFO,
    /**
     * 属性计算
     */
    CAL(true),
    /**
     * 战马抽奖
     */
    UserHorseLottery,
    /**
     * 将星图鉴
     */
    NEW_JX_TU_JIAN,
    /**
     * 一钩千金
     */
    YI_GOU_QIAN_JIN,
    /**
     * 机器人
     */
    ROBOT_HERO(true),
    /**
     * 疯狂抽卡历史信息
     */
    CRAZY_X_LOTTERY_HISTORY_INFO_DAO(true),
    /**
     * 用户结义信息
     */
    USER_SWORN_INFO(true),

    /**
     * 用户推荐信息
     */
    USER_SWORN_RECOMMEND(true),

    /**
     * 武将试用
     */
    USER_TRIAL_HERO(true),
    /**
     * 古宝
     */
    UserAncientTreasureCache,

    /**
     * 传世珍宝
     */
    ANCIENT_TREASURE(true),
    /**
     * 自选抽奖
     */
    SELF_SELECTED(true),
    /**
     * 业务额外加成处理器
     */
    BUSINESS_ADDITION_MANAGER(true),
    /**
     * 一元秒杀
     */
    FLASH_SALE,
    /**
     * 幸运转盘
     */
    LUCKY_WHEEL,
    /**
     * 组队闯关
     */
    TEAM_PASS,
    /**
     * 用户推荐信息
     */
    USER_TEAM_PASS_RECOMMEND(true),
    /**
     * 矿脉
     * */
    LODE(true),
    /**
     * 装备词条
     * */
    EQUIP_TEMPERING_SLOT(true),
    /**
     * 兵灵
     * */
    WEAPON_SOUL,
    /**
     * 军盟
     */
    ALLIANCE,
    /**
     * 军盟大掌柜
     */
    ALLIANCE_HEAD_SHOP_KEEPER(),
    /**
     * 军盟Boss
     */
    ALLIANCE_BOSS(true),
    /**
     * 魂阵
     */
    SOUL_ARRAY,
    /**
     * 器魂
     */
    INSTRUMENT_SOUL,
    /**
     * 2048
     */
    ACTIVITY_2048,
    /**
     * 超值连充
     */
    SUPER_RECHARGE,

    /**
     * 秘宝寻踪
     */
    MYSTIC_PATH(true),
    /**
     * 用户渠道充值
     */
    USER_CHANNEL_RECHARGE(),
    SPIRIT_ALTAR,
    ;

    /* 便于测试：下线将缓存内容移除，便于使修改的数据生效 */
    private static final boolean GOOD_FOR_TEST = true;

    public static void main(String[] args) {
        for (UserPropKey t : UserPropKey.values()) {
            System.out.println(t.toString() + "\t" + t.autoRemoveWhileLogout);
        }
    }

    /**
     * 在用户退出时，自动移除属性对象
     */
    public final boolean autoRemoveWhileLogout;

    UserPropKey() {
        this(false);
    }

    UserPropKey(boolean autoRemoveWhileLogout) {
        this.autoRemoveWhileLogout = autoRemoveWhileLogout;
    }

}
