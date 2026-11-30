package com.zyd.game.gm.configparam;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.ConfigParamValue;
import com.zyd.game.misc.configparam.publish.ConfigParamOverrideWriter;

/**
 * <b>运营参数的管理端逻辑</b>：白名单判定、到期时刻规则、写后读回。
 *
 * <h2>三条规则</h2>
 * <ul>
 * <li><b>写要过白名单</b>：{@code gm.params.hotfix-keys} 里没有 {@code 表.键} 就拒（403）。
 * 白名单为空 = 一个都不许改 —— 默认放行等于让 GM 能改任何参数，而「哪些能热改」是策划的决定。</li>
 * <li><b>撤销不看白名单</b>：撤销只会让参数回到 base，风险是负的。若某个键被从白名单里移除，
 * 而它的旧覆盖还在，禁止撤销等于让那条覆盖永远生效 —— 那是最坏的结果。</li>
 * <li><b>到期时刻必填（可缺省）且有上限</b>：缺省 = 24 小时，上限 = 30 天。
 * 「永不到期」是这一列要防的事，所以既不接受 0，也不接受一个 100 年后的数。</li>
 * </ul>
 *
 * <h2>写后为什么再读一次</h2>
 * 返回给页面的必须是<b>库里现在生效的那个值</b>，而不是请求里那个字符串。
 * 两者在「另一台 GM 同时改了这个键」时会不一样，而页面显示请求值会让操作员以为自己的改动生效了。
 *
 * <p><b>并发</b>：无状态（{@code store} / {@code writer} 自身线程安全），可共享。
 */
public final class GmConfigParamService {

    /** {@code config_override.Reason} 的列宽；超了会被 MySQL 截断或报错，入口先拒。 */
    private static final int MAX_REASON = 255;

    private final ConfigParamStore store;
    private final ConfigParamOverrideWriter writer;
    private final GmConfigParamProperties properties;
    private final LongSupplier clock;

    /**
     * 生产用构造：系统时钟。
     *
     * @param store      读取侧（合并 base 与覆盖）
     * @param writer     写入侧（只写覆盖表）
     * @param properties 配置（环境、白名单、到期上限）
     */
    public GmConfigParamService(
            ConfigParamStore store, ConfigParamOverrideWriter writer, GmConfigParamProperties properties) {
        this(store, writer, properties, System::currentTimeMillis);
    }

    /**
     * 指定时钟（用例要固定时间）。
     *
     * @param store      读取侧
     * @param writer     写入侧
     * @param properties 配置
     * @param clock      时钟（epoch 毫秒）
     */
    public GmConfigParamService(
            ConfigParamStore store, ConfigParamOverrideWriter writer,
            GmConfigParamProperties properties, LongSupplier clock) {
        this.store = store;
        this.writer = writer;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 列出参数（可按表过滤）。
     *
     * @param table 配置表逻辑名；{@code null} / 空白 = 全部
     * @return 按 {@code (表, 键)} 升序
     */
    public List<GmConfigParamView> list(String table) {
        List<GmConfigParamView> views = new ArrayList<GmConfigParamView>();
        for (ConfigParamValue value : store.all()) {
            if (table != null && !table.isBlank() && !value.table().equals(table)) {
                continue;
            }
            views.add(GmConfigParamView.of(value, properties.hotfixAllowed(value.table(), value.key())));
        }
        return views;
    }

    /**
     * 设置（或替换）一条覆盖。
     *
     * @param operator   操作员（来自认证会话，不由请求体给）
     * @param table      配置表逻辑名
     * @param key        参数键
     * @param value      覆盖值
     * @param reason     为什么改
     * @param expireAtMs 到期时刻；{@code null} = 用配置的默认值
     * @return 写完之后库里生效的视图
     * @throws HotfixNotAllowedException 该键不在白名单
     * @throws IllegalArgumentException  参数非法（含到期时刻越界）
     */
    public GmConfigParamView override(
            String operator, String table, String key, String value, String reason, Long expireAtMs) {
        requireText(table, "配置表名");
        requireText(key, "参数键");
        requireText(operator, "操作员");
        if (value == null) {
            throw new IllegalArgumentException("覆盖值不能是 null（空串是合法的值）");
        }
        if (reason != null && reason.length() > MAX_REASON) {
            throw new IllegalArgumentException("原因过长（上限 " + MAX_REASON + " 字符，实际 " + reason.length() + "）");
        }
        String fullKey = table + "." + key;
        if (!properties.hotfixAllowed(table, key)) {
            throw new HotfixNotAllowedException(fullKey, properties.hotfixKeyList());
        }

        long nowMs = clock.getAsLong();
        long effectiveExpire = expireAtMs == null ? nowMs + properties.defaultExpireMs() : expireAtMs;
        if (effectiveExpire <= nowMs) {
            throw new IllegalArgumentException("到期时刻必须晚于当前时刻（now=" + nowMs
                    + ", expireAtMs=" + effectiveExpire + "）");
        }
        if (effectiveExpire > nowMs + properties.maxExpireMs()) {
            // 上限存在的理由：没有上限时，「临时」覆盖可以写成 100 年后到期，
            // 于是它等价于永久的第二套配置 —— 而那正是这一列要防的事。
            throw new IllegalArgumentException("到期时刻超上限（最长 " + properties.maxExpireMs()
                    + " 毫秒 = " + (properties.maxExpireMs() / 86_400_000L) + " 天），实际距现在 "
                    + ((effectiveExpire - nowMs) / 86_400_000L) + " 天");
        }

        writer.override(properties.env(), table, key, value, operator, reason == null ? "" : reason,
                nowMs, effectiveExpire);
        return readBack(table, key);
    }

    /**
     * 撤销一条覆盖。
     *
     * @param table 配置表逻辑名
     * @param key   参数键
     * @return 撤销之后库里生效的视图（此时应回到 base）
     * @throws NoActiveOverrideException 本来就没有生效覆盖
     */
    public GmConfigParamView revoke(String table, String key) {
        requireText(table, "配置表名");
        requireText(key, "参数键");
        int revoked = writer.revoke(properties.env(), table, key);
        if (revoked == 0) {
            throw new NoActiveOverrideException(table + "." + key);
        }
        return readBack(table, key);
    }

    private GmConfigParamView readBack(String table, String key) {
        Optional<ConfigParamValue> value = store.value(table, key);
        if (value.isEmpty()) {
            // 刚写完却读不到：要么事务没提交，要么读侧指向了另一个环境/库。
            // 这种情况必须响亮 —— 静默返回一个空视图会让页面显示「未设置」，与操作结果矛盾。
            throw new IllegalStateException("写入后读不到 " + table + "." + key
                    + "（检查 gm.params.env 与 gm.params.jdbc.url 是否指向同一个库/环境）");
        }
        return GmConfigParamView.of(value.get(), properties.hotfixAllowed(table, key));
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }
}
