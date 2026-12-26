package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.risk.RiskSnapshotKeys;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>灰度分流（纯计算）</b>：决定一个账号这次落在哪个灰度组、能看到哪些区服。
 *
 * <h2>分组规则（按顺序，先命中先用）</h2>
 * <ol>
 *   <li>{@code login.canary.enabled=false} → 永远 {@code default}（未配置即旧行为）。</li>
 *   <li>客户端版本精确命中 {@code versionGroups} → 该组（按版本放量，不看账号）。</li>
 *   <li>否则按「账号 + 客户端版本」的稳定哈希取 {@code [0,100)}，落在哪个组的累计百分比内就是哪个组；
 *       都不落则 {@code default}。同一账号同一版本分组稳定，改百分比只是移动阈值。</li>
 * </ol>
 *
 * <h2>区服可见性</h2>
 * 区服标签里的 {@code canary:<组>} 声明「只对该组可见」；没有任何 canary 标签的区服对所有组可见。
 *
 * <p><b>为什么哈希要混入版本</b>：只按账号分桶时，改一次版本不会重新分配，灰度组会长期固定；
 * 混入版本让「按版本灰度」与「按人群灰度」可以正交使用，同时保持同版本内的稳定性。
 *
 * <p><b>无状态</b>：全部输入显式传入，可多线程共享，也便于用例固定输入。
 */
public final class CanaryRouter {

    /**
     * 默认组名（与 {@link RiskSnapshotKeys#DEFAULT_GROUP} 一致）。
     */
    public static final String DEFAULT_GROUP = RiskSnapshotKeys.DEFAULT_GROUP;

    private final LoginProperties.Canary config;

    /**
     * 运行时紧急回滚开关（S1 §3.3）：置位后等价 {@code login.canary.enabled=false}，
     * 所有账号回落到默认组；进程重启后恢复配置文件的值。
     */
    private final java.util.concurrent.atomic.AtomicBoolean runtimeDisabled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public CanaryRouter(LoginProperties.Canary config) {
        this.config = config == null ? LoginProperties.Canary.disabled() : config;
    }

    /** 运行时关闭分流（幂等；供 GM 一键回滚调用）。 */
    public void disable() {
        runtimeDisabled.set(true);
    }

    /** 是否被运行时禁用。 */
    public boolean runtimeDisabled() {
        return runtimeDisabled.get();
    }

    /**
     * 稳定桶 {@code [0,100)}：FNV-1a 风格整数散列，与 JVM/进程无关。
     */
    static int bucketOf(long accountId, String clientVersion) {
        long hash = 1469598103934665603L;
        String text = accountId + "|" + (clientVersion == null ? "" : clientVersion);
        for (int i = 0; i < text.length(); i++) {
            hash ^= text.charAt(i);
            hash *= 1099511628211L;
        }
        return (int) Math.floorMod(hash, 100L);
    }

    /**
     * 一个账号这次属于哪个灰度组。
     *
     * @param accountId     账号 id（{@code <= 0} 时只能按版本分流，否则落默认组）
     * @param clientVersion 客户端版本（可空）
     * @return 组名；未启用或未命中时 {@link #DEFAULT_GROUP}
     */
    public String groupOf(long accountId, String clientVersion) {
        if (!config.enabled() || runtimeDisabled.get()) {
            return DEFAULT_GROUP;
        }
        String version = clientVersion == null ? "" : clientVersion.trim();
        String byVersion = version.isEmpty() ? null : config.versionGroups().get(version);
        if (byVersion != null) {
            return byVersion;
        }
        if (accountId <= 0 || config.groups().isEmpty()) {
            return DEFAULT_GROUP;
        }
        int bucket = bucketOf(accountId, version);
        // 固定遍历顺序：配置来自不可变 Map，排序后结果与进程无关（不同实例必须给出同一分组）。
        List<String> names = new ArrayList<>(config.groups().keySet());
        java.util.Collections.sort(names);
        int cumulative = 0;
        for (String name : names) {
            cumulative += config.groups().get(name);
            if (bucket < cumulative) {
                return name;
            }
        }
        return DEFAULT_GROUP;
    }

    /**
     * 该组使用的风控快照分组（{@code risk:snapshot:{group}}）。
     *
     * @param group 灰度组
     * @return {@code snapshotGroupOf} 里的映射；没有映射时用组名本身
     */
    public String snapshotGroupOf(String group) {
        String normalized = group == null || group.isBlank() ? DEFAULT_GROUP : group.trim();
        String mapped = config.snapshotGroupOf().get(normalized);
        return mapped == null || mapped.isBlank() ? normalized : mapped.trim();
    }

    /**
     * 区服对该组是否可见。
     *
     * @param zone  区服（标签可空）
     * @param group 灰度组
     */
    public boolean visible(LoginProperties.Zone zone, String group) {
        if (zone == null) {
            return false;
        }
        String tag = zone.tag();
        if (tag == null || tag.isBlank()) {
            return true;
        }
        String normalized = group == null || group.isBlank() ? DEFAULT_GROUP : group.trim();
        List<String> declared = canaryGroups(tag);
        return declared.isEmpty() || declared.contains(normalized);
    }

    /**
     * 标签里声明的 canary 组（兼容 {@code # , ; |} 与空白分隔的多个标签）。
     */
    public List<String> canaryGroups(String tag) {
        List<String> result = new ArrayList<>();
        if (tag == null || tag.isBlank()) {
            return result;
        }
        String prefix = config.tagPrefix();
        for (String part : tag.trim().split("[#\\s,;|]+")) {
            String item = part.trim();
            if (item.startsWith(prefix)) {
                String name = item.substring(prefix.length()).trim();
                if (!name.isEmpty()) {
                    result.add(name);
                }
            }
        }
        return result;
    }
}
