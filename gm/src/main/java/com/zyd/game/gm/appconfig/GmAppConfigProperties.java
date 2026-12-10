package com.zyd.game.gm.appconfig;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 通用配置管理端的配置（{@code gm.app-config.*}）。
 *
 * <h2>为什么默认关闭</h2>
 * 这类写入直接改线上生效值（没有「覆盖层」可以回退），所以默认关；
 * 关着时接口 404 —— 那表示「这个部署没开」，不是路径写错。
 *
 * <h2>为什么要白名单</h2>
 * 一张表里可能有几十个键，其中一部分是「只能由导出流程改」的（例如影响发奖的倍率）。
 * 白名单为空 = <b>一个都不许改</b>；默认放行等于让 GM 能改任何配置。
 *
 * <p><b>为什么白名单里带类型与重启标记</b>：同一个键的元数据（类型、改了要不要重启）
 * 写在一个地方比分散在代码里可靠 —— GM 页面要显示「这是 BOOL 吗、改了要不要重启」，
 * 而写入时的类型校验也用它。键本身的类型在表里也存了一份（`ValueType`），
 * 白名单的作用是「这台部署允许改哪些、允许用什么类型改」。
 *
 * @param enabled 是否启用；默认 {@code false}
 * @param env     环境名（启用时必填）
 * @param jdbc    {@code platform_config} 库连接（启用时 {@code url} 必填）
 * @param writableKeys 允许 GM 改的键（{@code SCOPE/group.key}）；空 = 一个都不许改
 */
@ConfigurationProperties("gm.app-config")
public record GmAppConfigProperties(
        boolean enabled,
        String env,
        Jdbc jdbc,
        List<String> writableKeys) {

    /**
     * {@code platform_config} 库连接参数。
     *
     * @param url      JDBC URL（启用时必填）
     * @param username 用户名
     * @param password 口令（部署方用环境变量注入，<b>不进仓库</b>）
     * @param driver   驱动类名；为空按 URL 自动发现
     */
    public record Jdbc(String url, String username, String password, String driver) {
    }

    public GmAppConfigProperties {
        // 环境变量写成 GM_APP_CONFIG_WRITABLE_KEYS 时，空值会被绑定成 [""]，不过滤的话
        // 「一个空键」会进白名单，看起来配了、其实什么都没配。
        List<String> keys = new ArrayList<String>();
        if (writableKeys != null) {
            for (String key : writableKeys) {
                if (key != null && !key.isBlank()) {
                    keys.add(key.trim());
                }
            }
        }
        writableKeys = List.copyOf(keys);
    }

    /**
     * 这个键是否允许 GM 改。
     *
     * @param scope 作用域（{@code ENV} / {@code BIZ}）
     * @param group 命名空间
     * @param key   键
     * @return 白名单里有 {@code SCOPE/group.key} 才算允许
     */
    public boolean writable(String scope, String group, String key) {
        String normalizedGroup = group == null ? "" : group;
        String id = scope + "/" + (normalizedGroup.isEmpty() ? "" : normalizedGroup + ".") + key;
        return writableKeys.contains(id);
    }

    /** 白名单原样（拒绝时把「允许改哪些」告诉调用方）。 */
    public List<String> writableKeyList() {
        return writableKeys;
    }
}
