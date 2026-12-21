package com.zyd.game.gm.risk;

/**
 * <b>部署方注册的额外实体来源</b>（在线表、登录失败表、设备档案…）。
 *
 * <p>与 {@link EntitySource} 分开的理由：内核自己的来源（最近实体索引）也实现
 * {@link EntitySource}，如果组合来源直接收集全部 {@code EntitySource} Bean，
 * 就会把自己也收进去（自引用）。这个标记接口只匹配适配层提供的实现。
 *
 * <p>注册方式：提供 {@code ExtraEntitySource} Bean 即可，决策面自动合并
 * （去重、有界、单个失败不影响其他）。
 */
public interface ExtraEntitySource extends EntitySource {
}
