package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.MyResourceRoot;
import com.zyd.game.gameserver.db.DbDriverPreflight;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.ResourceDbConfigLoader;
import com.zyd.game.gameserver.db.runtime.DbManager;

import java.util.List;

/**
 * 配置链的「数据库」一步：<b>读资源库 → 体检驱动 → 体检 JDBC 监控 → 建池并登记库组</b>。
 *
 * <h2>为什么读一次、用一份</h2>
 * 配置树只读一次（{@link ResourceDbConfigLoader#load}），三件事都吃这同一份：
 * 驱动体检、监控体检、建池。分两次读会出现「体检时看到的是旧配置、建池时是新配置」，
 * 而那种不一致在日志里完全看不出来。
 *
 * <h2>顺序为什么不能换</h2>
 * <ol>
 *   <li><b>驱动体检在前</b>：建池是按配置里的驱动列去建的，驱动加载不到时报的是
 *       「Failed to load driver class ...」，看不出「驱动列与 classpath 不一致」这个根因。
 *       先体检一遍，把修法写在现场；</li>
 *   <li><b>监控体检在建池前</b>：{@code enableJdbcMonitor=true} 时外部实现会把驱动换成
 *       {@code com.p6spy.engine.spy.P6SpyDriver}、URL 换成 {@code jdbc:p6spy:...}。
 *       等到建池才失败，报的是「没有任何驱动能处理这个 URL」，指不到是哪一行配置要的监控。
 *       本工程已退出 {@code jdbcmonitor}/{@code p6spy}（没有 licenses 声明），
 *       所以这一项现在<b>一律</b>在加载期失败并指名库组/库（见 {@code DbMonitorPreflight}）。</li>
 * </ol>
 *
 * <p><b>失败语义</b>：三步任一失败都向上抛，启动链整体失败 —— 不降级成「没有库也能跑」，
 * 那会把「配置写错」变成「运行期随机 No database selected」。
 */
class DbConfigInitial implements ConfigInitial {

	@Override
	public void initial() {
		List<DbGroupSpec> groups = ResourceDbConfigLoader.load(MyResourceRoot.jdbc(), MyResourceRoot.appScopes());
		DbDriverPreflight.report(groups);
		DbManager.getInstance().init(groups);
	}

	@Override
	public void destory() {
		DbManager.getInstance().destroy();
	}

}
