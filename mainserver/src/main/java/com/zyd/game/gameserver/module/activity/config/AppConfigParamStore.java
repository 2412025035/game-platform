package com.zyd.game.gameserver.module.activity.config;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.appconfig.AppConfigEntry;
import com.zyd.game.misc.appconfig.AppConfigStore;
import com.zyd.game.misc.configparam.ConfigParamStore;
import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * <b>把 {@code app_config} 适配成「运营参数读取器」</b>：只取 {@code Scope=BIZ} 的行。
 *
 * <h2>为什么要有这个适配层</h2>
 * {@link GameParamCache} / {@link GameParams} 的取值 API（{@code intValue("item",
 * "flushIntervalMs", 1000)}）是业务代码已经在用的接口，<b>不该为了换表而全部改一遍</b>。
 * 这个类只做一件事：把一行 {@link AppConfigEntry} 映射成 {@link ConfigParamValue}
 * （{@code group} 当「表名」、{@code key} 当「键」、值当 base，没有覆盖层）。
 *
 * <h2>为什么只取 BIZ</h2>
 * {@code ENV} 类是「启动期读、可能要重启」的配置，混进这份周期刷新的快照里会给人
 * 「它也热更了」的错觉 —— 那正是 §9.3 要避免的假热更。ENV 的读侧单独做（见那份文档）。
 *
 * <h2>为什么没有合并</h2>
 * 上一个设计是 {@code override ?? base} 两层；{@code app_config} 只有一层，
 * 所以这里没有 {@code ConfigParamMerger}、也没有「遮蔽」这个概念。
 *
 * <h2>为什么全局项要换一个名字（{@value #GLOBAL_GROUP}）</h2>
 * {@code app_config} 的 {@code GroupName} 允许空串（全局），GM 用 {@code _} 表示它；
 * 但参数读法的「表名」是 {@link ConfigParamValue} 的必填字段（空表名直接抛
 * 「配置表名不能为空」）。两边的空值语义不一致，所以这里<b>显式改名</b>：
 * 空 group 的 BIZ 项在读法里叫 {@value #GLOBAL_GROUP}。
 * <p><b>代价</b>：如果一个活动真的叫 {@code global}，它的参数会和全局开关撞在一起 ——
 * 撞的表现是「同名键互相顶掉」。给活动表起名时避开这个词（这条约束写在
 * {@code user-guide} 的 app_config 一节）。
 *
 * <p><b>并发</b>：无状态（{@code store} 自身线程安全），可共享。
 */
public final class AppConfigParamStore implements ConfigParamStore {

    /**
     * 空 {@code GroupName}（全局）在参数读法里的表名。
     *
     * <p>选一个具体的词而不是空串，是因为读法的表名不能为空；选 {@code global} 是因为它
     * 在运营与策划的语汇里就是「全局」。
     */
    public static final String GLOBAL_GROUP = "global";

    private final AppConfigStore store;

    public AppConfigParamStore(AppConfigStore store) {
        if (store == null) {
            throw new IllegalArgumentException("store 不能是 null");
        }
        this.store = store;
    }

    @Override
    public List<ConfigParamValue> all() {
        List<ConfigParamValue> values = new ArrayList<ConfigParamValue>();
        for (AppConfigEntry entry : store.all(AppConfigEntry.Scope.BIZ)) {
            String table = entry.group().isEmpty() ? GLOBAL_GROUP : entry.group();
            // override 传 null：没有覆盖层了，生效值就是这一行的值。
            values.add(new ConfigParamValue(table, entry.key(), entry.value(), null));
        }
        return values;
    }

    /**
     * 当前配置版本号（排障用：与 GM 应答里的 {@code configVersion} 对不上就是没刷到）。
     *
     * @return 从未写过时返回 0
     */
    public long version() {
        return store.version();
    }
}
