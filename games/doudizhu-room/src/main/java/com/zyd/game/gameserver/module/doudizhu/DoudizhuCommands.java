package com.zyd.game.gameserver.module.doudizhu;

/**
 * 斗地主游戏命令字（{@code 3_*}，定义见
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

    private DoudizhuCommands() {
    }
}
