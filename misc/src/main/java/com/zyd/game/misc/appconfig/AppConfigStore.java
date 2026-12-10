package com.zyd.game.misc.appconfig;

import java.util.List;
import java.util.Optional;

/**
 * <b>通用配置的只读入口</b>（{@code app_config}）：一条 {@code SELECT}，没有合并。
 *
 * <h2>为什么「没有合并」值得单说</h2>
 * 上一个设计是「base + override 两层，读取时 {@code override ?? base}」，于是出现了一整类问题：
 * 同一个键可能同时有「还没到期的旧覆盖」与「刚写的新覆盖」、导出写进去的新 base 被覆盖遮住、
 * 「我导了库怎么没生效」。现在<b>只有一张表、一个值</b>，这些问题在结构上不存在了。
 * 谁改的在 {@link AppConfigEntry#updatedBy()} / {@link AppConfigEntry#reason()} 上。
 *
 * <h2>版本行：把周期轮询降到一行</h2>
 * {@link #version()} 只读 {@code app_config_version} 的一行。消费方（游戏服）应当
 * 「每 30 秒读版本 → 变了才 {@link #all()}」。全表也就几十到几百行，不读全表也不是性能问题，
 * 但版本号顺带解决了排障：GM 应答带 {@code configVersion=N}，游戏服 reload 后回报自己的版本号，
 * 对不上就是没刷到 —— 否则只能人肉对时间。
 *
 * <p><b>返回空不等于出错</b>：查不到的键返回空 {@link Optional} / 空列表。连库失败一律抛，
 * <b>不</b>折成空 —— 那会把「库连不上」变成「这个键不存在」，读取方会用默认值继续跑。
 *
 * <p><b>缓存不在这里做</b>：本层每次调用都读库。要缓存由消费方决定（游戏服是 {@code AppConfigCache}），
 * 并自己承担刷新判据（版本号）。
 *
 * <p><b>并发</b>：实现必须线程安全（游戏服会在多条会话 lane 上同时读）。
 */
public interface AppConfigStore {

    /**
     * 当前环境的全部通用配置（两类 Scope 都返回），按 {@code (Scope, GroupName, AppKey)} 升序。
     *
     * @return 空表表示这个环境一条配置都没有（不是 {@code null}）
     */
    List<AppConfigEntry> all();

    /**
     * 只要某一类 Scope 的配置。
     *
     * @param scope 作用域
     * @return 按 {@code (GroupName, AppKey)} 升序
     */
    default List<AppConfigEntry> all(AppConfigEntry.Scope scope) {
        return all().stream().filter(entry -> entry.scope() == scope).toList();
    }

    /**
     * 查一条配置。
     *
     * @param scope 作用域
     * @param group 命名空间（{@code ""} 表示全局）
     * @param key   键
     * @return 没有这个键时为空
     */
    default Optional<AppConfigEntry> value(AppConfigEntry.Scope scope, String group, String key) {
        String normalizedGroup = group == null ? "" : group;
        for (AppConfigEntry entry : all()) {
            if (entry.scope() == scope && entry.group().equals(normalizedGroup) && entry.key().equals(key)) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    /**
     * 当前环境的配置版本号（{@code app_config_version} 的一行）。
     *
     * @return 从未写过时返回 {@code 0}
     */
    long version();
}
