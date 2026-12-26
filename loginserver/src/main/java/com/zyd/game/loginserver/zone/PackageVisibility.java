package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.misc.config.CommonConfigCache;
import com.zyd.game.misc.config.PackageStateConfig;
import com.zyd.game.misc.config.PackageStateConfigCache;
import com.zyd.game.misc.config.TagsConfig;
import com.zyd.game.misc.consts.CommonConfigKeys;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>包体可见性</b>：按环境资源库的 {@code PackageStateConfig} 过滤区服展示与选服。
 *
 * <p>判定规则（优先级从高到低）：
 * <ol>
 *   <li>区服任一标签命中 {@code DenyZoneTags} → {@link Verdict#DENY}（不展示且拒绝选服）；</li>
 *   <li>{@code AllowedZoneTags} 非空且区服标签一个都没命中 → {@link Verdict#DENY}；</li>
 *   <li>区服任一标签命中 {@code HiddenZoneTags} → {@link Verdict#HIDDEN}（不展示，但允许直接选服）；</li>
 *   <li>其余 → {@link Verdict#ALLOW}。</li>
 * </ol>
 *
 * <p><b>配置缺失 fail-open</b>：未配置资源库、查不到 {@code (envId, packageId, version)} 的生效行、
 * 或该行 {@code IsUsing=0} 时，不做包体过滤（{@link Decision#filtered()} 为 {@code false}），
 * 由调用方记录告警/审计。
 *
 * <p><b>包版本</b>：取该环境资源库 {@code CommonConfig.defaultPackageVersion}（缺省 {@code 1.0}），
 * 不使用客户端上报的 {@code clientVersion}。
 */
public final class PackageVisibility {

    /**
     * 包版本缺省值（与 {@link LoginProperties#DEFAULT_PACKAGE_VERSION} 一致）。
     */
    public static final String DEFAULT_PACKAGE_VERSION = LoginProperties.DEFAULT_PACKAGE_VERSION;

    /**
     * 区服标签分隔符：兼容 {@code #}、逗号、分号、竖线与空白（与 canary 标签可共存）。
     */
    private static final String TAG_SEPARATOR = "[#\\s,;|]+";
    private final int envId;
    private final CommonConfigCache commonConfig;
    private final PackageStateConfigCache packageState;

    public PackageVisibility(int envId, CommonConfigCache commonConfig,
                             PackageStateConfigCache packageState) {
        if (envId <= 0) {
            throw new IllegalArgumentException("envId 必须为正整数：" + envId);
        }
        this.envId = envId;
        this.commonConfig = commonConfig;
        this.packageState = packageState;
    }

    /**
     * 未配置资源库时的占位：不做任何过滤（fail-open）。
     */
    public static PackageVisibility disabled(int envId) {
        return new PackageVisibility(envId, null, null);
    }

    /**
     * 规范化包体 id：trim 后必须是 1–10 位纯数字且不以 {@code 0} 开头（与
     * {@code PackageStateConfig} 的字符串主键口径一致）；不合法返回 {@code null}。
     */
    public static String normalizePackageId(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!trimmed.matches("[1-9][0-9]{0,9}")) {
            return null;
        }
        return trimmed;
    }

    /**
     * 解析区服标签串为标签集合（兼容 {@code # , ; |} 与空白）。
     */
    public static Set<String> parseZoneTags(String zoneTag) {
        if (zoneTag == null || zoneTag.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String part : zoneTag.trim().split(TAG_SEPARATOR)) {
            String tag = part.trim();
            if (!tag.isEmpty()) {
                result.add(tag);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    public int envId() {
        return envId;
    }

    /**
     * 该环境是否装配了包状态来源；{@code false} 时所有判定都是不过滤。
     */
    public boolean enabled() {
        return commonConfig != null && packageState != null;
    }

    /**
     * 解析当前包版本：取环境资源库 {@code defaultPackageVersion}，缺失/空白回退 {@code 1.0}。
     */
    public String resolveVersion() {
        if (commonConfig == null) {
            return DEFAULT_PACKAGE_VERSION;
        }
        String value = commonConfig.getValueAsString(
                CommonConfigKeys.DEFAULT_PACKAGE_VERSION.getKey(), DEFAULT_PACKAGE_VERSION);
        return value == null || value.isBlank() ? DEFAULT_PACKAGE_VERSION : value.trim();
    }

    /**
     * 为一次请求计算判定器（查询一次配置，供该请求内的多个区服复用）。
     *
     * @param packageId 已通过 {@link #normalizePackageId(String)} 的包 id
     */
    public Decision evaluate(String packageId) {
        if (!enabled()) {
            return Decision.unfiltered(DEFAULT_PACKAGE_VERSION, "package_state_source_unconfigured");
        }
        String version;
        try {
            version = resolveVersion();
        } catch (RuntimeException e) {
            return Decision.unfiltered(DEFAULT_PACKAGE_VERSION, "package_version_unavailable");
        }
        PackageStateConfig config = packageState.getPackageStateConfig(envId, packageId, version);
        if (config == null) {
            return Decision.unfiltered(version, "package_state_not_found");
        }
        return Decision.filtered(version, config.getZoneTagsConfig());
    }

    /**
     * 列表与选服共用的规则说明（便于单测/排查，不进入对外响应）。
     */
    public List<String> ruleSummary() {
        return List.of("deny > allowed-miss > hidden > allow");
    }

    /**
     * 包体判定结果。
     */
    public enum Verdict {
        /**
         * 可见且允许选服。
         */
        ALLOW,
        /**
         * 列表不展示，但允许直接选服。
         */
        HIDDEN,
        /**
         * 列表不展示，且拒绝选服。
         */
        DENY
    }

    /**
     * 一次请求的包体可见性判定上下文。不可变。
     */
    public static final class Decision {

        private final boolean filtered;
        private final String version;
        private final TagsConfig tags;
        private final String bypassReason;

        private Decision(boolean filtered, String version, TagsConfig tags, String bypassReason) {
            this.filtered = filtered;
            this.version = version;
            this.tags = tags;
            this.bypassReason = bypassReason;
        }

        static Decision filtered(String version, TagsConfig tags) {
            return new Decision(true, version, tags == null ? TagsConfig.empty() : tags, null);
        }

        static Decision unfiltered(String version, String reason) {
            return new Decision(false, version, TagsConfig.empty(), reason);
        }

        public boolean filtered() {
            return filtered;
        }

        public String version() {
            return version;
        }

        /**
         * 未过滤原因（如配置缺失/未启用）；已过滤时为 {@code null}。
         */
        public String bypassReason() {
            return bypassReason;
        }

        /**
         * 对单个区服判定；未过滤时恒 {@link Verdict#ALLOW}。
         */
        public Verdict verdict(LoginProperties.Zone zone) {
            if (!filtered || zone == null) {
                return Verdict.ALLOW;
            }
            Set<String> zoneTags = parseZoneTags(zone.tag());
            if (!Collections.disjoint(zoneTags, tags.getDenyTags())) {
                return Verdict.DENY;
            }
            if (!tags.getAllowedTags().isEmpty()
                    && Collections.disjoint(zoneTags, tags.getAllowedTags())) {
                return Verdict.DENY;
            }
            if (!Collections.disjoint(zoneTags, tags.getHiddenTags())) {
                return Verdict.HIDDEN;
            }
            return Verdict.ALLOW;
        }

        /**
         * 区服是否可在 {@code /zones} 列表中展示（DENY 与 HIDDEN 都不展示）。
         */
        public boolean displayable(LoginProperties.Zone zone) {
            return verdict(zone) == Verdict.ALLOW;
        }
    }
}
