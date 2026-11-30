package com.zyd.game.engine.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 线程安全的"复制并清空"列表，适用于生产者-消费者场景。
 * <p>
 * 设计思路：
 * <ul>
 *   <li>内部使用 ArrayList，但提供自动缩容机制避免高峰期内存暴涨后不回落</li>
 *   <li>{@link #getCopyListAndClear()} 原子性地复制当前列表内容并清空，供消费者批量处理</li>
 *   <li>缩容策略：当列表大小超过 shrinkSize 时，trimToSize 回收多余空间</li>
 * </ul>
 * <p>
 * 在 {@link com.zyd.game.engine.session.CloseSessionHandler} 中用于缓冲待关闭的会话任务。
 * <h2>并发约定（改这个类之前先读）</h2>
 * <ul>
 *   <li>全部状态（{@code list} 的<b>引用与内容</b>）都由 {@code lock} 保护：
 *       不持锁不读、不写。{@code size()} 这类"看起来只是读"的方法也要持锁，
 *       因为 {@code clearLocked()} 会替换 {@code list} 引用，不持锁可能读到旧引用。</li>
 *   <li><b>哪两条路径互斥</b>：生产者（{@link #add} / {@link #addAll}）、
 *       消费者（{@link #getCopyListAndClear}）、观测者（{@link #size}）三者两两互斥。</li>
 *   <li><b>为什么不能无锁</b>：{@code getCopyListAndClear()} 必须把"复制"和"清空"
 *       做成一个不可分割的步骤。若拆分（先复制、后清空，各自加锁），
 *       两次调用之间进入的元素会既没被复制、又被清掉 —— 表现为<b>静默丢任务</b>；
 *       反过来若"先清空后复制"，同一元素会出现在两个批次里 —— 表现为<b>重复关闭会话</b>。
 *       两者都不报错，只在压力下偶发，所以这里必须是真互斥。</li>
 *   <li><b>为什么用显式 {@link ReentrantLock} 而不是 {@code synchronized}</b>（仓库约定 §二）：
 *       {@link #getCopyListAndClear()} 内部需要调用清空逻辑，显式锁能把"哪一段持锁"
 *       写成 {@link #clearLocked()} 这样的独立方法，锁的边界在代码里看得见、便于审查。</li>
 * </ul>
 * <h2>所有权与"可丢/不可丢"</h2>
 * <ul>
 *   <li>{@link #getCopyListAndClear()} 返回的是<b>私有副本</b>（新 {@code ArrayList}）：
 *       调用方拿到后可以长期持有、随意修改，不影响本对象；本对象此后也不再引用这些元素。</li>
 *   <li>批次语义是<b>不可丢</b>：一旦进入本列表，就一定会被某一次
 *       {@code getCopyListAndClear()} 取走（由上面的原子性保证）。</li>
 *   <li>没有元素时返回 {@link Collections#emptyList()}（不可变单例），
 *       <b>不是</b>内部字段：过去返回的是一个共享的可变空列表，
 *       调用方一旦往里 {@code add}，该元素会"凭空"出现在后续每一次空批次里。
 *       现在这种误用会立刻抛 {@link UnsupportedOperationException}，而不是静默污染。</li>
 * </ul>
 *
 * @param <T> 列表元素类型
 */
public class CopyAndClearList<T> {

	// CopyAndClearList实际List的类型选择？
	// 如果选ArrayList，高峰期会使list扩容到很大，内存暴涨后不会回落
	// 如果选LinkedList，每次添加都要新节点，频繁插入对GC是个压力
	// 折中选择：ArrayList+自动缩容
	private final int initCapacity;
	private final int shrinkSize;

	/**
	 * 保护 {@link #list}（引用与内容）的互斥锁。
	 * <p>
	 * 必须是<b>可重入</b>锁：{@link #getCopyListAndClear()} 在持锁状态下会调用
	 * {@link #clearLocked()}（该方法约定"调用方已持锁"，自身不加锁），
	 * 而 {@link #clear()} 也会复用同一段逻辑。
	 */
	private final ReentrantLock lock = new ReentrantLock();

	/** 待消费元素。只在持锁期间访问（读或写）。 */
	private List<T> list;

	/**
	 * @param initCapacity
	 *            初始容量
	 * @param shrinkSize
	 *            设置的值不应频繁达到，否则性能更差
	 */
	public CopyAndClearList(int initCapacity, int shrinkSize) {
		this.initCapacity = initCapacity;
		this.shrinkSize = shrinkSize;
		this.list = new ArrayList<T>(initCapacity);
	}

	public void addAll(Collection<T> t) {
		lock.lock();
		try {
			this.list.addAll(t);
		} finally {
			lock.unlock();
		}
	}

	public void add(T t) {
		lock.lock();
		try {
			this.list.add(t);
		} finally {
			lock.unlock();
		}
	}

	/**
	 * 原子性地取走当前全部元素：复制成私有副本、并清空本列表。
	 * <p>
	 * 返回的列表归调用方所有（可长期持有、可修改）；本对象不再引用这些元素。
	 * 无元素时返回不可变的空列表。
	 *
	 * @return 本次批次的私有副本，永不为 {@code null}
	 */
	public List<T> getCopyListAndClear() {
		lock.lock();
		try {
			if (list.isEmpty()) {
				// Collections.emptyList() 本身就是单例，每次调用不产生新对象
				return Collections.emptyList();
			}
			ArrayList<T> copy = new ArrayList<T>(list);
			clearLocked();
			return copy;
		} finally {
			lock.unlock();
		}
	}

	public void clear() {
		lock.lock();
		try {
			clearLocked();
		} finally {
			lock.unlock();
		}
	}

	/**
	 * 清空并在必要时缩容。
	 * <p>
	 * <b>调用方必须已持有 {@link #lock}</b>：本方法不自己加锁，是为了让
	 * "复制 + 清空"能在同一个临界区里完成（见类注释）。
	 */
	private void clearLocked() {
		int oldSize = list.size();
		list.clear();
		if (oldSize >= shrinkSize) {
			list = new ArrayList<T>(initCapacity);
		}
	}

	public int size() {
		lock.lock();
		try {
			return list.size();
		} finally {
			lock.unlock();
		}
	}
}