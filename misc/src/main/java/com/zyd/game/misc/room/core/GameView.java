package com.zyd.game.misc.room.core;

import java.util.Arrays;

/**
 * 某个观察者看到的游戏视图（不透明字节载荷）。
 *
 * <p>每款游戏在自己的 proto 里定义 {@code XxxView}，这里只承载编码后的字节；
 * 框架把它塞进 {@code RoomStateNotify.gameView}（见设计 §5.3）。
 *
 * @param payload 编码后的视图；防御性拷贝，不可为 {@code null}
 */
public record GameView(byte[] payload) {

    public GameView {
        payload = payload == null ? new byte[0] : payload.clone();
    }

    @Override
    public byte[] payload() {
        return payload.clone();
    }

    /** 空视图（不在座 / 无可展示内容）。 */
    public static GameView empty() {
        return new GameView(new byte[0]);
    }

    /** 内容相等（含字节比较）。 */
    public boolean sameAs(GameView other) {
        return other != null && Arrays.equals(payload, other.payload);
    }
}
