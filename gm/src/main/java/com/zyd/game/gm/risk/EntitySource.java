package com.zyd.game.gm.risk;

import java.util.List;

/**
 * <b>决策面的实体来源（可插拔）</b>：本轮「看哪些实体」。
 *
 * <h2>为什么是接口而不是直接扫 Redis</h2>
 * 生产上不能对键空间做 {@code KEYS} / 全量 {@code SCAN}。实体从哪来因部署而异：
 * 最近有信号的实体索引、在线表、登录失败表、设备档案……每个来源只回答「我这边有一批」，
 * 由 {@link EntitySources} 合并后交给证据读取器。
 *
 * <h2>契约</h2>
 * <ul>
 *   <li>返回 {@code {类型短码, id}} 对（如 {@code {"u", "42"}}）；</li>
 *   <li>必须快速、有界、线程安全；不能做键扫描；</li>
 *   <li>可以返回空列表，但不要返回 {@code null}（合并时会兜住，但那是最后一道防线）。</li>
 * </ul>
 */
@FunctionalInterface
public interface EntitySource {

    /** 本轮的实体（类型短码 + id）。 */
    List<String[]> entities();

    /** 来源名（诊断与日志用；默认匿名的实现多是 lambda）。 */
    default String name() {
        return "anonymous";
    }
}
