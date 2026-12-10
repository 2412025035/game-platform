package com.zyd.game.misc.configparam;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * <b>只读的运营参数入口</b>：{@code 生效值 = override ?? base}。
 *
 * <p><b>谁用它</b>：游戏服读自己关心的那几个键；GM 读「base → 覆盖 → 谁 / 为什么 / 已生效多久」；
 * 跨服/战斗服读与玩法开关相关的键。三者都是<b>只读</b> —— 写 base 的是导出流程
 * （{@code config-export} 的 {@code ParamPublishMain} 生成 SQL）或 GM 的一键发布
 * （{@code configparam.publish} 的 {@code ConfigParamBaseWriter}），写覆盖的是 GM 的接口。
 * 接口分开是为了让消费方在<b>编译期</b>就拿不到写库能力（同 {@code GameplayConfigStore}
 * 与 {@code GameplayConfigPublisher} 的取舍）。
 *
 * <p><b>返回空不等于出错</b>：查不到的键返回空 {@link Optional} / 空表。连库失败一律抛，
 * <b>不</b>折成空 —— 那会把「库连不上」变成「这个参数不存在」，而后者会让调用方用默认值继续跑。
 *
 * <p><b>缓存不在这里做</b>：本层的每次调用都会读库（两条 {@code SELECT}）。缓存要回答
 * 「什么时候失效」，而运营参数的失效条件有两类（导出/发布换了 base、覆盖被撤销），
 * 放在本层会让「谁负责刷新」变成两个答案。要缓存由消费方决定，并自己承担刷新判据。
 *
 * <p><b>并发</b>：实现必须线程安全（游戏服会在多条会话 lane 上同时读）。
 */
public interface ConfigParamStore {

    /**
     * 当前环境的全部参数（base 与生效覆盖合并后），按 {@code (表, 键)} 升序。
     *
     * <p>这是本接口唯一的<b>原始</b>方法，{@link #value(String, String)} 与
     * {@link #table(String)} 都由它派生 —— 需要多个键的调用方应当只调一次本方法，
     * 而不是循环调用 {@code value}（那会每个键读两次库）。
     */
    List<ConfigParamValue> all();

    /**
     * 查一个键的生效值与来源。
     *
     * @return 既没有 base 也没有生效覆盖时为空
     */
    default Optional<ConfigParamValue> value(String table, String key) {
        for (ConfigParamValue value : all()) {
            if (value.table().equals(table) && value.key().equals(key)) {
                return Optional.of(value);
            }
        }
        return Optional.empty();
    }

    /**
     * 取一张表的全部生效值（{@code 键 → 生效值}），顺序与 {@link #all()} 一致。
     *
     * @return 这张表没有任何参数时返回空表
     */
    default Map<String, String> table(String table) {
        Map<String, String> values = new LinkedHashMap<String, String>();
        for (ConfigParamValue value : all()) {
            if (value.table().equals(table)) {
                values.put(value.key(), value.effectiveValue());
            }
        }
        // 用 unmodifiableMap 而不是 Map.copyOf：后者不保序，而这里的顺序要能稳定复现
        // （同一份数据两次读出来的 Map 打印出来不一样，diff 与工单截图就都是噪声）。
        return Collections.unmodifiableMap(values);
    }
}
