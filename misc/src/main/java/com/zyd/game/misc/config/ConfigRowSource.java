package com.zyd.game.misc.config;

import java.util.List;

/**
 * <b>配置表的只读来源</b>（端口）：把"怎么连库"与"怎么用配置"分开。
 *
 * <p><b>为什么需要这个端口，而不是让缓存直接拿 {@code Jdbc}</b>：缓存要能在<b>没有库</b>的机器上被用例覆盖
 * （本仓库的惯例是"没库就 {@code Assume} 跳过"，但配置解析逻辑不该跟着一起跳）。
 * 有了这个端口，用例可以喂固定的行，把"缺失键取默认值""{@code #} 分隔""只收生效行"这些判据全部钉住，
 * 而真正连库的实现只有 {@link JdbcConfigRowSource} 一个类。
 *
 * <p><b>为什么返回 {@code List<String>} 而不是类型化对象</b>：这一层的职责是"把一行搬过来"，
 * 类型化交给调用方（{@link PackageStateConfig#fromRow} 与 {@code CommonConfigCache} 里的两列映射）。
 * 若把 SQL 与映射都放进实现类，配置格式一变就要改实现类，而"格式"其实是<b>业务</b>的事。
 *
 * <p><b>契约</b>：
 * <ul>
 *   <li>返回的每一行是<b>一个 {@code List}，顺序与 SQL 的列顺序一致</b>，元素可以为 {@code null}（库里就是 NULL）；</li>
 *   <li>不做任何解析与默认值填充 —— 那是调用方的事；</li>
 *   <li>失败必须抛异常（{@code DataAccessException} 或运行时异常），<b>不允许返回空列表冒充"配置是空的"</b>：
 *       后者会让一次连库失败变成"所有配置消失"，而日志里看起来一切正常。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须可被多个线程同时调用（配置刷新可能由调度线程触发、也可能由管理命令触发）。
 *
 * <p><b>边界</b>：只读。写入配置走部署/管理流程，不在本模块。
 */
public interface ConfigRowSource {

    /**
     * 执行一条查询并把所有行按列顺序返回。
     *
     * @param sql 完整的 SELECT 语句（由调用方写死，<b>不要</b>把外部输入拼进来）
     * @return 行列表；表为空时返回空列表，<b>不返回 {@code null}</b>
     */
    List<List<String>> query(String sql);
}
