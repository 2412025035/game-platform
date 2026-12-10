/**
 * 区服相关事件：目前只有开服天数变化（{@code ZoneOpenDaysChangeEvent}）。
 *
 * <p><b>定位</b>：区服状态变化的事件载体，订阅者按「开服第几天」做时间相关的刷新。
 *
 * <p><b>依赖方向</b>（实测）：依赖 {@code event} 与 {@code user}（事件里带用户/区服标识）；
 * {@code user} 也依赖本包 —— 与 {@code event.user} 同理，双向边来自「事件承载对象」。
 *
 * <p><b>边界</b>：本包只有一个事件类型，新增时先确认它是不是真的「跨包共享」；
 * 只在 {@code zone} 内部用的通知不要放这里，避免把包变成「所有事件都往里塞」的桶。
 */
package com.zyd.game.gameserver.event.zone;
