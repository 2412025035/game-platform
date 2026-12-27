package com.zyd.game.engine.message.pingpong;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import com.zyd.game.engine.api.message.pingpong.PingPongResponse;

import io.netty.buffer.ByteBuf;

/**
 * P2-2：PB 心跳响应复用一致性。
 * <p>
 * {@code PingPongResponse_ToPB.clear()} 曾误把 {@code hasExtraData} 置 true，
 * 导致同一线程复用响应时，从第二次起恒写 16 字节全 0（clientTimestamp/serverTimestamp
 * 都被 clear 归零）——这是行为缺陷，不是纯冗余。本用例钉住 clear 之后回到"无附加数据"状态。
 */
public class PingPongResponseReuseTest {

    @Test
    public void pbResponseAfterClearDoesNotEmitZeroTimestamps() {
        PingPongResponse response = new PingPongResponse_ToPB();
        response.setClientTimestamp(1234.5);
        response.setServerTimestamp(6789.0);
        assertEquals("带时间戳时 2 个 double", 4 + 1 + 16, framedLength(response));

        response.clear();
        assertEquals("clear 之后回到无附加数据（不是 16 字节 0）", 4 + 1, framedLength(response));
    }

    /** 走 Response.getData 的真实组帧路径（与线上完全一致）。 */
    private static int framedLength(PingPongResponse response) {
        ByteBuf buf = response.getData(1);
        try {
            return buf.readableBytes();
        } finally {
            buf.release();
        }
    }
}
