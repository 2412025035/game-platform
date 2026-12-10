package com.zyd.game.gm.appconfig;

import com.zyd.game.misc.appconfig.AppConfigEntry;

/**
 * <b>管理页面看到的一行通用配置</b>：值 + 类型 + 生效方式 + 来源。
 *
 * <h2>为什么把「改了要不要重启」拆成两个字段</h2>
 * {@link #restartRequired()} 是<b>数据里的声明</b>（这个键是否属于「启动期读」那类），
 * {@link #scope()} 是<b>机制</b>（ENV 还是 BIZ）。页面要显示的是前者 ——
 * 运维关心的是「我点了保存，要不要重启」，而不是「这属于哪个枚举」。
 *
 * <p>{@link #ageMs} 与上一个设计的「已生效多久」同一个理由：没有到期时刻之后，
 * 「这个值被谁在什么时候改成这样」是唯一的风险点，必须一眼可见。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param env             环境名
 * @param scope           {@code ENV} / {@code BIZ}
 * @param group           命名空间（空串 = 全局）
 * @param key             键
 * @param value           值（已按类型规范化的原文）
 * @param type            {@code STRING/INT/LONG/BOOL}
 * @param restartRequired {@code true} = 改了必须重启才生效（只可能出现在 ENV 类）
 * @param updatedBy       谁改的
 * @param reason          为什么改
 * @param updatedAtMs     写入时刻（epoch 毫秒）
 * @param ageMs           已生效多久（毫秒）
 * @param version         该行所属的批次号
 * @param writable        当前部署是否允许改这个键（白名单）
 */
public record GmAppConfigView(
        String env,
        String scope,
        String group,
        String key,
        String value,
        String type,
        boolean restartRequired,
        String updatedBy,
        String reason,
        long updatedAtMs,
        long ageMs,
        long version,
        boolean writable) {

    /**
     * 由存储侧的值对象构造视图（按系统时钟算「已生效多久」）。
     *
     * @param entry    一行配置
     * @param writable 当前部署是否允许改它
     * @return 视图
     */
    public static GmAppConfigView of(AppConfigEntry entry, boolean writable) {
        return of(entry, writable, System.currentTimeMillis());
    }

    /**
     * 由存储侧的值对象构造视图（指定「现在」，便于用例断言年龄）。
     *
     * @param entry    一行配置
     * @param writable 当前部署是否允许改它
     * @param nowMs    当前时刻（epoch 毫秒）
     * @return 视图
     */
    public static GmAppConfigView of(AppConfigEntry entry, boolean writable, long nowMs) {
        return new GmAppConfigView(
                entry.env(),
                entry.scope().name(),
                entry.group(),
                entry.key(),
                entry.value(),
                entry.type().name(),
                entry.restartRequired(),
                entry.updatedBy(),
                entry.reason(),
                entry.updatedAtMs(),
                Math.max(0L, nowMs - entry.updatedAtMs()),
                entry.version(),
                writable);
    }
}
