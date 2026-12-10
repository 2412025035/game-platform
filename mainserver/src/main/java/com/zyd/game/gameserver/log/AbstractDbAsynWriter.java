package com.zyd.game.gameserver.log;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>{@link DbAsynWriter} 的公共骨架</b>：两个触发条件（累计条数、周期）与一把刷新锁。
 *
 * <p><b>为什么用 {@link ReentrantLock} 而不是 {@code synchronized}</b>：模块约定禁用
 * {@code synchronized}；而且这里要的是「同一时刻只有一条刷新在写库」，
 * 锁的范围只包住真正的写入，不包住缓冲区的取用。
 *
 * <p><b>{@code triggerFlushState} 的作用</b>：多条线程同时要求刷新时，只让一条真正去刷，
 * 其余直接返回 —— 否则高峰期会出现 N 条线程排队等同一把锁，而它们要刷的是同一份数据。
 *
 * <p><b>丢弃语义</b>：刷新失败时本类<b>不</b>重试（重试策略属于具体写入方），
 * 但必须让失败可见：由子类记日志并把失败条数计入统计，不要在这里默默吞掉。
 */
abstract class AbstractDbAsynWriter implements DbAsynWriter {

	private final String name;
	private final long periodMS;
	private final ReentrantLock lock = new ReentrantLock();
	private final int sizeTriggerFlush;
	private final AtomicInteger counter4TriggerFlush = new AtomicInteger(0);
	private final AtomicBoolean triggerFlushState = new AtomicBoolean(false);

	public AbstractDbAsynWriter(String name, long periodMS, int sizeTriggerFlush) {
		super();
		this.name = name;
		this.periodMS = periodMS;
		this.sizeTriggerFlush = sizeTriggerFlush;
	}

	@Override
	final public String getName() {
		return name;
	}

	@Override
	final public long getPeriodMS() {
		return periodMS;
	}

	@Override
	final public void flush(boolean block) {
		if (block) {
			lock.lock();
		} else {
			if (!lock.tryLock()) {
				return;
			}
		}
		try {
			flushInner();
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<AbstractDbAsynWriter> flush db writer error! name={}", name, t);
		} finally {
			lock.unlock();
		}
	}

	final protected void count(int increment) {
		if (counter4TriggerFlush.addAndGet(increment) >= sizeTriggerFlush) {
			if (triggerFlushState.compareAndSet(false, true)) {
				DbAsynWriterManager.instance.executeFlush(this);
				counter4TriggerFlush.set(0);
				triggerFlushState.set(false);
			}
		}
	}

	abstract protected void flushInner();

}
