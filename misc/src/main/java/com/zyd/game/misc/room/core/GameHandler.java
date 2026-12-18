package com.zyd.game.misc.room.core;

import java.util.Optional;

/**
 * 游戏规则插件（见设计 §3）。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li><b>不阻塞</b>：不得做 IO、睡眠、等待 —— 房间 actor 的 mailbox 是全局排队点；</li>
 *   <li><b>不发网络、不写库</b>：推送经 {@link GameContext#send}，结算由框架负责；</li>
 *   <li><b>不持有线程</b>：需要延时用 {@link GameContext#armTimer}；</li>
 *   <li><b>不泄漏状态</b>：一局结束清理局面，下一局从 {@link #onStart} 重新初始化。</li>
 * </ul>
 *
 * <p>所有回调都在房间串行上下文里被调用，插件无需自己加锁。
 */
public interface GameHandler {

    /** 游戏类型，与 {@link RoomType#gameType()} 对应。 */
    String gameType();

    /**
     * 开局：发牌、初始化局面。
     *
     * @param ctx 上下文
     * @return 成功则房间进入 {@code PLAYING}；失败则回 {@code WAITING}
     */
    StartResult onStart(GameContext ctx);

    /**
     * 玩家游戏命令（框架已完成登录 / 座位 / 阶段的基础校验）。
     *
     * @param ctx    上下文
     * @param userId 发送者
     * @param cmd    命令
     */
    void onCommand(GameContext ctx, long userId, GameCommand cmd);

    /**
     * 玩家断线（座位已标记 {@code OFFLINE}，插件可暂停或继续倒计时）。
     *
     * @param ctx    上下文
     * @param userId 断线玩家
     */
    default void onPlayerOffline(GameContext ctx, long userId) {
    }

    /**
     * 玩家重连（框架已先下发全量视图）。
     *
     * @param ctx    上下文
     * @param userId 重连玩家
     */
    default void onPlayerOnline(GameContext ctx, long userId) {
    }

    /**
     * 玩家离场：插件必须保证当前局面能安全移除该玩家（或决定托管到局末）。
     *
     * @param ctx    上下文
     * @param userId 离场玩家
     */
    void onPlayerExit(GameContext ctx, long userId);

    /**
     * 计时器到期（框架已校验代数，插件只处理当前回合）。
     *
     * @param ctx  上下文
     * @param kind 超时种类名
     */
    void onTimeout(GameContext ctx, String kind);

    /**
     * 托管时替该座位给出默认合法操作。
     *
     * @param ctx    上下文
     * @param userId 托管玩家
     * @return 默认操作；无法操作时返回空（框架代发「过」由插件在 {@link #onTimeout} 里决定）
     */
    default Optional<GameCommand> trusteeMove(GameContext ctx, long userId) {
        return Optional.empty();
    }

    /**
     * 该观察者看到的局面。
     *
     * @param ctx    上下文
     * @param userId 观察者
     * @return 视图；手牌、底牌等私有信息必须只对本人出现
     */
    GameView viewFor(GameContext ctx, long userId);

    /**
     * 结算：产出分数变化与战绩摘要。
     *
     * @param ctx 上下文
     * @return 结算结果，不得为 {@code null}
     */
    SettlementOutcome settle(GameContext ctx);

    /** 房间回收前的清理。 */
    default void onDestroy(GameContext ctx) {
    }
}
