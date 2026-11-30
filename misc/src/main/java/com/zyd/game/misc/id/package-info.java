/**
 * <b>Id 生成</b>：在应用侧产生「需要当业务标识」的 id。
 *
 * <p><b>为什么需要这个包</b>：用数据库自增主键当业务标识时，写入必须<b>立刻</b>拿回 id，
 * 于是这些表就没法进入「攒内存 + 定时批量刷库」—— 批量的前提是不等单行的返回值。
 * 详见 {@link com.zyd.game.misc.id.IdGenerator} 的类注释。
 *
 * <p><b>唯一性边界</b>：{@link com.zyd.game.misc.id.LocalIdGenerator} 只在
 * <b>单写者</b>场景唯一（同一张表只有一个进程写）。多写者要么用
 * {@code mainserver} 的号段发号器（{@code DbIdGenerator}，号段表 + CAS），
 * 要么用 Redis {@code INCRBY} 预取号段。
 *
 * <p><b>不做什么</b>：不读全局配置（节点号由调用方传，便于用例验证「不同节点不撞号」）、
 * 不建连接（号段版由宿主提供存储）。
 */
package com.zyd.game.misc.id;
