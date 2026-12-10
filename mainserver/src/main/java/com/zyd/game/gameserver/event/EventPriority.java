package com.zyd.game.gameserver.event;

/**
 * 常用的事件处理优先级：数值大的先执行。
 */
public class EventPriority {
	
	/** 最高优先级 */
	public static final byte HIGHEST = Byte.MAX_VALUE;
	/** 高优先级 */
	public static final byte HIGH = 1;
	/** 中优先级，同{@code EventPriority#DEFAULT} */
	public static final byte MEDIUM = 0;
	/** 默认优先级，同{@code EventPriority#MEDIUM} */
	public static final byte DEFAULT = Subscribe.DEFAULT_PRIORITY;
	/** 低优先级 */
	public static final byte LOW = -1;
	/** 最低优先级（2026-11-19 修正：原值是 {@code Byte.MAX_VALUE}，与 {@code HIGHEST} 相同，属笔误） */
	public static final byte LOWEST = Byte.MIN_VALUE;

}
