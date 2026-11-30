package com.zyd.game.gm.configparam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import com.zyd.game.misc.configparam.ConfigParamBase;
import com.zyd.game.misc.configparam.ConfigParamMerger;
import com.zyd.game.misc.configparam.ConfigParamOverride;
import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.ConfigParamValue;
import com.zyd.game.misc.configparam.publish.ConfigParamOverrideWriter;

/**
 * 管理端用例的替身：一个内存里的 {@code config_param} + {@code config_override}。
 *
 * <p><b>为什么合并走真的 {@link ConfigParamMerger}</b>：这个替身只该替「数据库」，
 * 不该替「合并规则」。若在这里另写一份合并，用例就测不到真实规则（覆盖优先、到期失效），
 * 而它俩的分歧只在真库用例里才会暴露。
 *
 * <p>同时实现读写两个接口，是为了让用例能直接观察「写进去之后读出来是什么」。
 */
final class FakeParams implements ConfigParamStore, ConfigParamOverrideWriter {

    private final Map<String, String> base = new LinkedHashMap<String, String>();

    private final Map<String, ConfigParamOverride> overrides = new LinkedHashMap<String, ConfigParamOverride>();

    private long nowMs;

    int overrideCalls;

    int revokeCalls;

    FakeParams(long nowMs) {
        this.nowMs = nowMs;
    }

    /** 预置一条 base 值（模拟导出流程写进来的）。 */
    FakeParams base(String table, String key, String value) {
        base.put(table + "|" + key, value);
        return this;
    }

    /** 预置一条生效覆盖。 */
    FakeParams override(String table, String key, String value, String operator, long expireAtMs) {
        overrides.put(table + "|" + key,
                new ConfigParamOverride(table, key, value, operator, "预置", expireAtMs));
        return this;
    }

    void now(long nowMs) {
        this.nowMs = nowMs;
    }

    @Override
    public List<ConfigParamValue> all() {
        List<ConfigParamBase> baseRows = new ArrayList<ConfigParamBase>();
        for (Map.Entry<String, String> entry : new TreeMap<String, String>(base).entrySet()) {
            String[] parts = entry.getKey().split("\\|", 2);
            baseRows.add(new ConfigParamBase(parts[0], parts[1], entry.getValue()));
        }
        return ConfigParamMerger.merge(baseRows, new ArrayList<ConfigParamOverride>(overrides.values()), nowMs);
    }

    @Override
    public int override(String env, String table, String key, String value,
                        String operator, String reason, long nowMs, long expireAtMs) {
        overrideCalls++;
        boolean had = overrides.remove(table + "|" + key) != null;
        overrides.put(table + "|" + key,
                new ConfigParamOverride(table, key, value, operator, reason, expireAtMs));
        return had ? 1 : 0;
    }

    @Override
    public int revoke(String env, String table, String key) {
        revokeCalls++;
        return overrides.remove(table + "|" + key) != null ? 1 : 0;
    }

    /** 当前库里的覆盖条数（用例用它断言「拒掉的请求没有写进去」）。 */
    int overrideCount() {
        return overrides.size();
    }

    Optional<ConfigParamOverride> overrideOf(String table, String key) {
        return Optional.ofNullable(overrides.get(table + "|" + key));
    }
}
