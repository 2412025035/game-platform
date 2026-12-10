/**
 * <b>遗留工具</b>：只剩两件仍在使用的工具，其余已清空。
 *
 * <p><b>本包不再是「通用工具箱」</b>：这里曾经有 30 多个类（区间、随机箱、队列、
 * 时间、字符/数字/集合包装、压缩、序列化等），其中绝大多数在包外零引用，
 * 已于 2026-11-24 删除。此刻保留的两个类都有真实调用方：
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.util.CopyAndClearList} —— 日志写入方的批量搬运；</li>
 *   <li>{@link com.zyd.game.gameserver.util.MessageUtil} —— 只负责建空消息。</li>
 * </ul>
 *
 * <p><b>新代码不要往这里加</b>：
 * <ul>
 *   <li>纯字符串/集合/数值工具放 {@code base-util} 的 {@code com.zyd.game.base.util}；</li>
 *   <li>与某个业务（用户、区服、日志、调度）相关的逻辑放那个业务自己的包，
 *       不要在这里再造一个「谁都能用的名字」。</li>
 * </ul>
 *
 * <p><b>为什么原来的类会被删</b>：它们不只是「没人用」，还会误导后来者 ——
 * 看到 {@code TimeHelper}/{@code TimePointOfDay}/{@code QueryUtil} 这种名字，
 * 很自然会以为「项目里已经有统一口径」，于是复制它们的用法，
 * 把已经废弃的约定重新扩散出去。零引用的代码不是资产，是噪声。
 */
package com.zyd.game.gameserver.util;