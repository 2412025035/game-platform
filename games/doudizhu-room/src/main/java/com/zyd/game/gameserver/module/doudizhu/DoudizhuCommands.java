package com.zyd.game.gameserver.module.doudizhu;

/**
 * 斗地主协议常量（{@code 3_*} 命令字与消息名，定义见
 * {@code proto/com/zyd/game/gameserver/module/doudizhu/doudizhu.proto}）。
 *
 * <p>放在房间插件模块而不是游戏服监听器里：handler、监听器注解与跨服房间单元都要用同一套命令字，
 * 各写一份字符串会在改号段时只改到一边。
 */
public final class DoudizhuCommands {

    /** 叫分。 */
    public static final String BID = "3_0";

    /** 出牌。 */
    public static final String PLAY = "3_1";

    /** 过牌。 */
    public static final String PASS = "3_2";

    /** 提示（插件另发 3_3 HintResp）。 */
    public static final String HINT = "3_3";

    /** 发牌通知（下行）。 */
    public static final String DEAL_NOTIFY = "3_100";

    /** 轮到谁通知（下行）。 */
    public static final String TURN_NOTIFY = "3_101";

    /** 出牌 / 过牌通知（下行）。 */
    public static final String PLAYED_NOTIFY = "3_102";

    /** 游戏内错误通知（下行）。 */
    public static final String ERROR_NOTIFY = "3_200";

    // ---------------------------------------------------------------- 协议消息名（描述符池按简单名拼包名）

    public static final String BID_REQ = "BidReq";
    public static final String BID_RESP = "BidResp";
    public static final String PLAY_REQ = "PlayReq";
    public static final String PLAY_RESP = "PlayResp";
    public static final String PASS_RESP = "PassResp";
    public static final String HINT_RESP = "HintResp";
    public static final String DEAL_NOTIFY_MSG = "DealNotify";
    public static final String TURN_NOTIFY_MSG = "TurnNotify";
    public static final String PLAYED_NOTIFY_MSG = "PlayedNotify";
    public static final String ERROR_NOTIFY_MSG = "DdzErrorNotify";
    public static final String VIEW_MSG = "DdzView";
    public static final String PLAYER_VIEW_MSG = "DdzPlayerView";
    public static final String TABLE_PLAY_MSG = "DdzTablePlay";

    private DoudizhuCommands() {
    }
}
