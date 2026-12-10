package com.zyd.game.gameserver.db;

/**
 * 库组名与库别名的<b>字面量常量</b>。
 *
 * <p><b>定位</b>：对外是「业务代码里写库名时用的唯一来源」，对内是「与资源库数据对齐的常量表」。
 * 退出外部数据库访问层（{@code dbconnector}）时，外部同名类的 {@code public static final String}
 * 逐个照抄过来 —— <b>值一个都不能改</b>：它们直接对应资源库 {@code LogicDbSource.GroupName} /
 * {@code AliasName} 里的字符串，改一个就是「启动后找不到库组」。
 *
 * <p><b>为什么是常量而不是枚举</b>：这些名字出现在配置表里、也出现在 SQL 拼接与日志里，
 * 调用方既需要 {@code String}（{@code getDbGroup(name)}），也需要「有哪些名字」的清单；
 * 枚举会逼着每个调用点多一次 {@code name()}，而清单本来就能从资源库读出来
 * （{@link com.zyd.game.gameserver.db.runtime.DbManager#getDbGroupNameList()}）。
 *
 * <p><b>失效条件</b>：资源库里新增了库组，这里没有对应常量时不会报错 —— 调用方只能写字面量。
 * 所以新增库组时要顺手加一行，否则「哪些库组存在」会重新散落到各处的字符串里。
 *
 * <p><b>并发</b>：纯常量，不可变。
 */
public final class DbNames {

    /** 资源库：配置表（{@code ResourceConf} / {@code CommonConfig} 等）所在的库组。 */
    public static final String RESOURCE = "resource";

    /** 配置库组。 */
    public static final String CONFIG = "config";

    /** 用户库组（按 userId 分片）。 */
    public static final String USER = "user";

    /** 用户日志库组。 */
    public static final String USER_LOG = "userlog";

    /** 区服库组。 */
    public static final String ZONE = "zone";

    /** 区服日志库组。 */
    public static final String ZONE_LOG = "zonelog";

    /** 内存态库组。 */
    public static final String MEMORY = "memory";

    /** 账号库组。 */
    public static final String ACCOUNT = "account";

    /** 渠道库组。 */
    public static final String CHANNEL = "channel";

    /** SDK 库组。 */
    public static final String SDK = "sdk";

    /** 战区库组。 */
    public static final String WARZONE = "warzone";

    private DbNames() {
    }
}
