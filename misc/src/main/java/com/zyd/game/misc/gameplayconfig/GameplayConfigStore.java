package com.zyd.game.misc.gameplayconfig;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * <b>只读</b>的玩法配置入口：查版本、按版本取内容。
 *
 * <p><b>游戏服只需要这个接口</b>：登录时比对版本、需要时取内容。发布能力在
 * {@link GameplayConfigPublisher}，两者分开是为了让游戏服的组合根<b>在编译期</b>
 * 就拿不到写库的能力（同 {@code misc.warzone} 与 {@code misc.warzone.publish} 的取舍）。
 *
 * <p><b>返回空表不等于出错</b>：{@link #content(String, long)} 对一个不存在的
 * {@code (族, 版本)} 返回空表 —— 合法族的内容永远非空（空族发布被拒，见
 * {@link GameplayConfigPublisher}）。所以「空表」只有一种含义：这个版本不存在。
 * 连库失败一律抛（{@code DataAccessException}），<b>不</b>折成空表 ——
 * 那会把「库连不上」变成「所有配置都不存在」。
 *
 * <p><b>并发</b>：实现必须线程安全（游戏服会在多条会话 lane 上同时读）。
 */
public interface GameplayConfigStore {

    /** 所有配置族的当前版本，按族名升序。 */
    List<GameplayConfigVersion> versions();

    /**
     * 某一族的当前版本。
     *
     * @return 从未发布过时为空（而不是一个 {@code version=0} 的记录 ——
     *         调用方要能区分「这族不存在」与「这族存在但还没发布」）
     */
    Optional<GameplayConfigVersion> version(String family);

    /**
     * 取某个版本的内容。
     *
     * @return 该 {@code (族, 版本)} 不存在时返回空表（见类注释）
     */
    Map<String, String> content(String family, long version);

    /**
     * 取某一族<b>当前生效</b>版本的内容。
     *
     * @return 该族从未发布时返回空表
     */
    Map<String, String> currentContent(String family);
}
