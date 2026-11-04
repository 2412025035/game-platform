package com.zyd.game.engine.api.message;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.netty.buffer.ByteBuf;

/**
 * 守住 {@link Response#getData(int)} 的<b>扇出契约</b>：一次序列化 + 按收件人数 retain。
 *
 * <h2>为什么这条必须有用例</h2>
 * 帧同步的容量就压在这条契约上：一帧发给 100 个玩家，必须是
 * <b>序列化一次、引用计数 +100</b>，而不是"每人各序列化一次"。
 * 后者在 20Hz × 1 万玩家时会变成每秒 20 万次序列化 —— 瓶颈会从传输层突然变成 CPU/GC，
 * 而且现象是"人数一多就整体变慢"，很难归因到某一行代码。
 *
 * <p>
 * 这条契约目前只写在 {@code Response} 的注释里（"多接收者场景下要按接收者数量做相应次数的 retain"）。
 * 散文式的约定会漂移：有人把 {@code getData} 改成"每收件人一次"时，功能测试全绿、只有吞吐掉了。
 *
 * <h2>它断言三件事</h2>
 * <ol>
 *   <li><b>序列化只发生一次</b>：{@code writeTo} 与 {@code estimateDataLength} 各只被调用 1 次，
 *       与收件人数无关；</li>
 *   <li><b>引用计数按人数 retain</b>：{@code refCnt() == numOfRecipients}，
 *       于是"每人 release 一次"正好归零；</li>
 *   <li><b>内容与单收件人一致</b>：同一帧发给 100 人和发给 1 人，字节完全相同
 *       （扇出不能因为人数改变内容）。</li>
 * </ol>
 *
 * <h2>并发约定</h2>
 * JUnit 默认单线程；只碰 Netty 的池化缓冲，用例结束前把引用计数释放干净（否则泄漏检测会报）。
 */
public class ResponseFanOutTest {

    /** 消息体长度：取一个非零值，好让"内容一致"这条断言真的能发现差异。 */
    private static final int BODY_BYTES = 64;

    /**
     * 单收件人：序列化一次、refCnt=1、长度 = 4 字节长度前缀 + 1 字节类型 + 消息体。
     */
    @Test
    public void singleRecipientSerializesOnce() {
        CountingResponse response = new CountingResponse();
        ByteBuf data = response.getData(1);
        try {
            assertEquals("单收件人也只该序列化一次", 1, response.writeToCalls);
            assertEquals("单收件人不需要额外 retain", 1, data.refCnt());
            assertEquals("线上格式 = 4 字节总长 + 1 字节类型 + 消息体",
                    4 + 1 + BODY_BYTES, data.readableBytes());
        } finally {
            data.release();
        }
        assertEquals("释放后引用计数必须归零（否则每帧泄漏一块 direct buffer）", 0, data.refCnt());
    }

    /**
     * 多收件人：<b>仍然只序列化一次</b>，refCnt = 人数，逐人 release 后归零。
     * <p>
     * 这是帧同步扇出的核心契约：100 人一帧 = 1 次序列化 + 100 次 release。
     */
    @Test
    public void fanOutToManyRecipientsStillSerializesOnce() {
        int recipients = 100;
        CountingResponse response = new CountingResponse();
        ByteBuf data = response.getData(recipients);
        try {
            assertEquals("扇出不能每收件人序列化一次（那会把帧同步的瓶颈从传输层变成 CPU/GC）",
                    1, response.writeToCalls);
            assertEquals("预估长度也只该算一次", 1, response.estimateCalls);
            assertEquals("引用计数必须等于收件人数，否则第二个收件人写出时就会被过度释放",
                    recipients, data.refCnt());
        } finally {
            for (int i = 0; i < recipients; i++) {
                data.release();
            }
        }
        assertEquals("每人 release 一次之后必须归零", 0, data.refCnt());
    }

    /**
     * 扇出不能改变内容：100 人份的字节必须与 1 人份逐字节相同。
     * <p>
     * 若将来有人为了"每人定制头部"而改成每人一次序列化，这条会立刻失败。
     */
    @Test
    public void fanOutPayloadIsIdenticalToSingleRecipient() {
        CountingResponse single = new CountingResponse();
        ByteBuf singleData = single.getData(1);
        CountingResponse many = new CountingResponse();
        ByteBuf manyData = many.getData(100);
        try {
            byte[] expected = new byte[singleData.readableBytes()];
            singleData.getBytes(singleData.readerIndex(), expected);
            byte[] actual = new byte[manyData.readableBytes()];
            manyData.getBytes(manyData.readerIndex(), actual);
            assertEquals("同一帧发给 100 人与发给 1 人的字节必须完全一致",
                    expected.length, actual.length);
            for (int i = 0; i < expected.length; i++) {
                assertEquals("第 " + i + " 字节不一致（扇出改动了内容）", expected[i], actual[i]);
            }
            assertTrue("前提：消息体不能是空的，否则这条断言没有分辨力", expected.length > BODY_BYTES);
        } finally {
            singleData.release();
            for (int i = 0; i < 100; i++) {
                manyData.release();
            }
        }
    }

    /**
     * 计数用的响应：记录 {@code writeTo} / {@code estimateDataLength} 被调用几次，并写出一段可校验的内容。
     */
    private static final class CountingResponse extends Response {

        private int writeToCalls;
        private int estimateCalls;

        @Override
        public byte getMessageType() {
            return 0x42;
        }

        @Override
        protected int estimateDataLength() {
            estimateCalls++;
            return BODY_BYTES;
        }

        @Override
        protected void writeTo(ByteBuf output) {
            writeToCalls++;
            for (int i = 0; i < BODY_BYTES; i++) {
                output.writeByte(i);
            }
        }
    }
}
