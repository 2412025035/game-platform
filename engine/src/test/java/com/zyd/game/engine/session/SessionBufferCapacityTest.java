package com.zyd.game.engine.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.constants.ConfigConst;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * P0-1：会话级上行累积器的容量必须随 {@code tcpInByteNumLimit} 放大，且 UDP/KCP 不分配它。
 *
 * <h2>它守的是什么（2026-12-04 实测的缺陷）</h2>
 * 过去 {@code SessionImpl} 把累积器上限写死成
 * {@link ConfigConst#TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY}（8KB），而模板里的
 * {@code tcpInByteNumLimit} 是 64KB。于是 TCP / WebSocket 收到一条 16KB 的<b>合法</b>帧时，
 * {@code AbstractInboundHandler.feedAndDispatch} 里的 {@code inByteBuffer.put(byteBuf)} 直接抛
 * {@code IndexOutOfBoundsException}，被 {@code exceptionCaught} 当成读异常并<b>断开合法连接</b>。
 *
 * <h2>1:1 判据</h2>
 * 把 {@code SessionImpl.recommendedInBufferMaxCapacity} 改回固定 8KB，
 * {@link #sixteenKilobyteChunkFitsWhenMaxCapacityIsDerivedFromSixtyFourKilobyteLimit()} 会失败
 * （它用的容量就来自那个函数）。{@link #legacyEightKilobyteCapacityCannotHoldSixteenKilobyteChunk()}
 * 是同一缺陷的正面复现：固定 8KB 时写 16KB 必然溢出。
 *
 * <p>并发约定：JUnit 默认单线程；每条会话在 {@code finally} 里关闭以释放池化缓冲。
 */
public class SessionBufferCapacityTest {

    @Test
    public void recommendedCapacityCoversConfiguredFrameLimit() {
        int limit = 65536;
        int capacity = SessionImpl.recommendedInBufferMaxCapacity(limit);
        assertTrue("上限必须能装下一条最大帧（长度前缀 + 帧体），实际=" + capacity,
                capacity >= ConfigConst.MESSAGE_BYTE_NUM_SIZE + limit);
        assertTrue("上限不能低于旧的 8KB 下限，实际=" + capacity,
                capacity >= ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY);
    }

    @Test
    public void recommendedCapacityKeepsLegacyFloorForSmallLimits() {
        assertEquals("小上限也必须保留 8KB 下限（不能比改造前更小）",
                ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY,
                SessionImpl.recommendedInBufferMaxCapacity(1024));
    }

    @Test
    public void zeroCapacityMeansNoBufferAndCloseDoesNotThrow() {
        EmbeddedChannel channel = new EmbeddedChannel();
        SessionImpl session = new SessionImpl(channel, "127.0.0.1", 0) {
        };
        try {
            assertNull("0 表示不使用会话级累积器（UDP/KCP 走 dispatchFramesOnly）", session.getInByteBuffer());
            session.close("test");
            channel.runPendingTasks();
        } finally {
            channel.close();
        }
    }

    @Test
    public void sixteenKilobyteChunkFitsWhenMaxCapacityIsDerivedFromSixtyFourKilobyteLimit() {
        int capacity = SessionImpl.recommendedInBufferMaxCapacity(65536);
        EmbeddedChannel channel = new EmbeddedChannel();
        SessionImpl session = new SessionImpl(channel, "127.0.0.1", capacity) {
        };
        try {
            MyByteBuffer buffer = session.getInByteBuffer();
            assertNotNull("TCP/WebSocket 会话必须有会话级累积器", buffer);
            byte[] chunk = new byte[16 * 1024];
            buffer.put(Unpooled.wrappedBuffer(chunk));
            assertEquals("16KB 的合法帧必须完整进入累积器", chunk.length, buffer.readableBytes());
        } finally {
            session.close("test");
            channel.close();
        }
    }

    @Test
    public void legacyEightKilobyteCapacityCannotHoldSixteenKilobyteChunk() {
        EmbeddedChannel channel = new EmbeddedChannel();
        SessionImpl session = new SessionImpl(channel, "127.0.0.1",
                ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY) {
        };
        try {
            MyByteBuffer buffer = session.getInByteBuffer();
            assertNotNull(buffer);
            try {
                buffer.put(Unpooled.wrappedBuffer(new byte[16 * 1024]));
                fail("8KB 上限不应能装下 16KB 数据（说明本用例没有复现旧缺陷）");
            } catch (IndexOutOfBoundsException expected) {
                // 预期：旧上限下 put 溢出 —— 正是改造前「合法大包被断开」的根因
            }
        } finally {
            session.close("test");
            channel.close();
        }
    }
}
