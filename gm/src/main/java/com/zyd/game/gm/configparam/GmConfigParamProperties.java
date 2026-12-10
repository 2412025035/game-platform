package com.zyd.game.gm.configparam;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 运营参数管理端配置（{@code gm.params.*}）。
 *
 * <p><b>默认关闭</b>：{@link #enabled} 为 {@code false} 时既不建连接池也不注册接口，
 * 访问 {@code /api/gm/config-params} 得到 <b>404</b> —— 那表示「这个部署没开参数管理」，
 * 不是接口写错。与审计的「默认开启、缺库拒绝启动」方向相反，原因是两者的失败后果不同：
 * 审计关掉是「没留痕」，而参数管理关掉只是「少一个页面」。
 *
 * <p><b>白名单必须显式配</b>：{@link #hotfixKeys} 为空时<b>任何键都不能改</b>
 * （每个写请求都回 403 并说明「该键由导出管，需发版」）。默认放行等于让 GM 能改任何参数，
 * 而「哪些参数允许热改」是策划/运维的决定，不该由代码默认。
 *
 * <p><b>到期时刻的两项配置已删除（2026-12-10）</b>：{@code defaultExpireMs} /
 * {@code maxExpireMs} 随「临时覆盖」一起去掉。覆盖长期生效、只能显式撤销，
 * 所以没有任何时间参数可配。代价是「忘了撤销」，由 GM 列表的「已生效多久」与审计来兜。
 *
 * @param enabled    是否启用运营参数管理；默认 {@code false}
 * @param env        环境名（{@code config_param.Env}），启用时必填
 * @param jdbc       {@code platform_config} 库连接（启用时 {@code url} 必填）
 * @param hotfixKeys 允许 GM 热改的键（{@code 表.键}）；空 = 一个都不许改
 */
@ConfigurationProperties("gm.params")
public record GmConfigParamProperties(
        boolean enabled,
        String env,
        Jdbc jdbc,
        List<String> hotfixKeys) {

    /**
     * {@code platform_config} 库连接参数。
     *
     * @param url      JDBC URL（启用时必填）
     * @param username 用户名
     * @param password 口令（由部署方通过环境变量注入，<b>不进仓库</b>）
     * @param driver   驱动类名；为空按 URL 自动发现
     */
    public record Jdbc(String url, String username, String password, String driver) {
    }

    public GmConfigParamProperties {
        // 环境变量写成 GM_PARAMS_HOTFIX_KEYS 时，空值会被绑定成 [""]（一个空串元素），
        // 而不是空列表 —— 不过滤的话「一个空键」会进白名单，看起来像配了、其实什么都没配。
        List<String> keys = new java.util.ArrayList<String>();
        if (hotfixKeys != null) {
            for (String key : hotfixKeys) {
                if (key != null && !key.isBlank()) {
                    keys.add(key.trim());
                }
            }
        }
        hotfixKeys = List.copyOf(keys);
    }

    /**
     * 这个键是否允许 GM 热改。
     *
     * @param table 配置表逻辑名
     * @param key   参数键
     * @return 白名单里有 {@code 表.键} 才算允许
     */
    public boolean hotfixAllowed(String table, String key) {
        return hotfixKeys.contains(table + "." + key);
    }

    /** 白名单原样（用于拒绝时把「允许改哪些」告诉调用方）。 */
    public List<String> hotfixKeyList() {
        return hotfixKeys;
    }
}