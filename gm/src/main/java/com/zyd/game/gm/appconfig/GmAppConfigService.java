package com.zyd.game.gm.appconfig;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.appconfig.AppConfigEntry;
import com.zyd.game.misc.appconfig.AppConfigStore;
import com.zyd.game.misc.appconfig.AppConfigWriter;

/**
 * <b>通用配置的管理端逻辑</b>：白名单判定 + 写后读回 + 「改了要不要重启」的实话。
 *
 * <h2>三条规则</h2>
 * <ul>
 * <li><b>写要过白名单</b>：{@code gm.app-config.writable-keys} 里没有
 *     {@code SCOPE/group.key} 就拒（403）。白名单为空 = 一个都不许改。</li>
 * <li><b>写后读回</b>：返回给页面的必须是<b>库里现在那个值</b>，不是请求里那个字符串。
 *     两者在「另一台 GM 同时改了这个键」时不一样，而页面显示请求值会让操作员以为生效了。</li>
 * <li><b>类型校验在写之前</b>：{@code DEBUG=tru} 会被 {@code parseBoolean} 静默变成 false，
 *     所以值先按 {@code ValueType.normalize} 过一遍，非法直接拒（一个字节都不写）。</li>
 * </ul>
 *
 * <h2>为什么这里要回「需重启」</h2>
 * {@code ENV} 类里 {@@code RestartRequired=1} 的键改了要重启才生效。应答里不说这一句，
 * 运维会以为「点了保存就生效了」，然后在排障时把方向引到代码上。这是本设计里
 * 「假热更」的唯一防线，所以它在应答结构里是一等公民（{@link GmAppConfigView} 的字段）。
 *
 * <p><b>并发</b>：无状态（{@code store} / {@code writer} 自身线程安全），可共享。
 */
public final class GmAppConfigService {

    private final AppConfigStore store;
    private final AppConfigWriter writer;
    private final GmAppConfigProperties properties;

    public GmAppConfigService(AppConfigStore store, AppConfigWriter writer,
                              GmAppConfigProperties properties) {
        if (store == null || writer == null || properties == null) {
            throw new IllegalArgumentException("store / writer / properties 都不能是 null");
        }
        this.store = store;
        this.writer = writer;
        this.properties = properties;
    }

    /**
     * 列出配置。
     *
     * @param scope 只看某一类；{@code null} / 空白 = 两类都返回
     * @param group 只看某个命名空间；{@code null} / 空白 = 全部
     * @return 按 {@code (Scope, Group, Key)} 升序
     */
    public List<GmAppConfigView> list(String scope, String group) {
        AppConfigEntry.Scope scopeFilter = scope == null || scope.isBlank()
                ? null : AppConfigEntry.Scope.parse(scope);
        String groupFilter = group == null || group.isBlank() ? null : group.trim();
        List<GmAppConfigView> views = new ArrayList<GmAppConfigView>();
        for (AppConfigEntry entry : store.all()) {
            if (scopeFilter != null && entry.scope() != scopeFilter) {
                continue;
            }
            if (groupFilter != null && !entry.group().equals(groupFilter)) {
                continue;
            }
            views.add(GmAppConfigView.of(entry, writable(entry)));
        }
        return views;
    }

    /**
     * 设置一条配置（不存在则插入）。
     *
     * @param operator        操作员（来自认证会话，不由请求体给）
     * @param scope           {@code ENV} 或 {@code BIZ}
     * @param group           命名空间（可空 = 全局）
     * @param key             键
     * @param value           值
     * @param type            {@code STRING/INT/LONG/BOOL}；空 = STRING
     * @param restartRequired 改了是否必须重启（只对 ENV 有意义；BIZ 传 true 会被忽略并说明）
     * @param reason          为什么改（可空）
     * @return 写完之后库里那一行
     * @throws GmAppConfigNotAllowedException 该键不在白名单
     * @throws IllegalArgumentException       参数非法，或值不符合 type
     */
    public GmAppConfigView put(String operator, String scope, String group, String key, String value,
                               String type, boolean restartRequired, String reason) {
        requireText(operator, "操作员");
        requireText(key, "键");
        AppConfigEntry.Scope actualScope = AppConfigEntry.Scope.parse(scope);
        String actualGroup = group == null ? "" : group;
        if (!properties.writable(actualScope.name(), actualGroup, key)) {
            throw new GmAppConfigNotAllowedException(
                    actualScope + "/" + (actualGroup.isEmpty() ? "" : actualGroup + ".") + key,
                    properties.writableKeyList());
        }
        AppConfigEntry.ValueType actualType = AppConfigEntry.ValueType.parse(type);
        // 类型校验放在这里而不是交给 writer：service 的契约要明确「值不符合类型 = 一个字节都不写」，
        // 而 writer 的 normalize 只是第二道防线（它要先开事务才知道能不能写）。
        String normalized = actualType.normalize(value);
        // BIZ 的键不可能是「改了要重启」—— 那会让人误以为要重启才生效。
        boolean actualRestart = actualScope == AppConfigEntry.Scope.ENV && restartRequired;
        writer.put(properties.env(), actualScope, actualGroup, key, normalized, actualType,
                actualRestart, operator, reason == null ? "" : reason);
        return readBack(actualScope, actualGroup, key);
    }

    /**
     * 删掉一条配置（= 该键不存在，读它的代码回落到默认值）。
     *
     * @param operator 操作员
     * @param scope    {@code ENV} 或 {@code BIZ}
     * @param group    命名空间（可空）
     * @param key      键
     * @param reason   为什么删（可空）
     * @return 删除之前那一行（用于页面对比）
     * @throws GmAppConfigNotFound 本来就没有这个键
     */
    public GmAppConfigView delete(String operator, String scope, String group, String key,
                                  String reason) {
        requireText(operator, "操作员");
        requireText(key, "键");
        AppConfigEntry.Scope actualScope = AppConfigEntry.Scope.parse(scope);
        String actualGroup = group == null ? "" : group;
        // 删除不看白名单：删掉只会让值回到默认，风险是负的；而键被从白名单移除后
        // 又禁止删除，等于让那条旧值永远生效 —— 那是最坏的结果。
        AppConfigEntry before = store.value(actualScope, actualGroup, key)
                .orElseThrow(() -> new GmAppConfigNotFound(actualScope + "/"
                        + (actualGroup.isEmpty() ? "" : actualGroup + ".") + key));
        writer.delete(properties.env(), actualScope, actualGroup, key, operator,
                reason == null ? "" : reason);
        return GmAppConfigView.of(before, properties.writable(
                actualScope.name(), actualGroup, key));
    }

    /** 当前配置版本（排障用：与游戏服回报的版本号对不上就是没刷到）。 */
    public long version() {
        return store.version();
    }

    /** 环境名（页面显示用）。 */
    public String env() {
        return properties.env();
    }

    private boolean writable(AppConfigEntry entry) {
        return properties.writable(entry.scope().name(), entry.group(), entry.key());
    }

    private GmAppConfigView readBack(AppConfigEntry.Scope scope, String group, String key) {
        AppConfigEntry entry = store.value(scope, group, key).orElseThrow(() ->
                new IllegalStateException("写入后读不到 " + scope + "/" + group + "." + key
                        + "（检查 gm.app-config.env 与 gm.app-config.jdbc.url 是否指向同一个库/环境）"));
        return GmAppConfigView.of(entry, true);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }
}
