package com.zyd.game.rpc.usercall;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * {@link KickOutCodec} 的线格式：<b>往返一致 + 对畸形载荷响亮失败</b>。
 *
 * <h2>为什么畸形载荷要单独测</h2>
 * 长度前缀是跨进程边界上的<b>攻击面</b>：不校验就 {@code new byte[len]}，
 * 一个 4 字节的 {@code 0x7fffffff} 就能让对端分配 2GB。用例用「伪造长度」直接打这条路径，
 * 判据是**抛 IllegalArgumentException 而不是 OOM**。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code readString} 里的长度上限判断 → {@link #oversizedLengthIsRejectedWithoutAllocating()} 红
 * （会抛 OutOfMemoryError 或读到截断错误）。
 */
public class KickOutCodecTest {

    private final KickOutCodec codec = new KickOutCodec();

    @Test
    public void requestRoundTripsIncludingChinesePrompt() {
        KickOutRequest request = new KickOutRequest(1001L, "游戏配置已更新，请重新登录获取最新内容。", "req-1");

        Object[] decoded = codec.decodeRequest(codec.encodeRequest(new Object[] {request}));

        assertEquals(1, decoded.length);
        assertEquals(request, decoded[0]);
    }

    @Test
    public void replyRoundTrips() {
        for (KickOutReply reply : new KickOutReply[] {KickOutReply.ok(), KickOutReply.userOffline(),
                KickOutReply.duplicate()}) {
            Object decoded = codec.decodeReply(codec.encodeReply(reply));
            assertEquals(reply, decoded);
        }
    }

    @Test
    public void wrongArgumentTypeIsRejected() {
        try {
            codec.encodeRequest(new Object[] {"not-a-request"});
            fail("参数类型不对必须抛 —— 静默编码会让对端解出默认值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("KickOutRequest"));
        }
    }

    @Test
    public void unknownVersionIsRejected() {
        byte[] payload = codec.encodeRequest(new Object[] {new KickOutRequest(1L, "p", "r")});
        payload[0] = 2;
        try {
            codec.decodeRequest(payload);
            fail("版本不支持必须抛（两端必须同时上线）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("版本"));
        }
    }

    @Test
    public void oversizedLengthIsRejectedWithoutAllocating() {
        byte[] payload = headerWithPromptLength(Integer.MAX_VALUE);
        try {
            codec.decodeRequest(payload);
            fail("伪造的长度必须被拒绝，否则对端会按它分配内存");
        } catch (IllegalArgumentException expected) {
            assertTrue("要指出是长度非法，实际：" + expected.getMessage(),
                    expected.getMessage().contains("长度非法"));
        }
    }

    /**
     * 略超上限的长度也要拒绝（敏感性验证用这条：它不会真的去分配 2GB）。
     *
     * <p>去掉长度校验时这里会读 1025 字节 → 载荷被截断 → 报「被截断」而不是「长度非法」，
     * 用例红 —— 这正是「校验在分配之前」的判据。
     */
    @Test
    public void lengthJustAboveCapIsRejected() {
        byte[] payload = headerWithPromptLength(1025);
        try {
            codec.decodeRequest(payload);
            fail("超过上限的长度必须被拒绝（在分配之前）");
        } catch (IllegalArgumentException expected) {
            assertTrue("要指出是长度非法（而不是读失败），实际：" + expected.getMessage(),
                    expected.getMessage().contains("长度非法"));
        }
    }

    @Test
    public void trailingBytesAreRejected() {
        byte[] valid = codec.encodeRequest(new Object[] {new KickOutRequest(1L, "p", "r")});
        byte[] withTail = new byte[valid.length + 1];
        System.arraycopy(valid, 0, withTail, 0, valid.length);
        try {
            codec.decodeRequest(withTail);
            fail("尾部多余字节说明两端版本不一致，必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("尾部"));
        }
    }

    @Test
    public void emptyPayloadIsRejected() {
        try {
            codec.decodeReply(new byte[0]);
            fail("空载荷必须抛");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("为空"));
        }
    }

    @Test
    public void promptTooLongIsRejectedBeforeEncoding() {
        String tooLong = "x".repeat(KickOutRequest.MAX_PROMPT_LENGTH + 1);
        try {
            new KickOutRequest(1L, tooLong, "r");
            fail("提示文案超长必须抛（跨进程字段要有上限）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("prompt"));
        }
    }

    @Test
    public void blankRequestIdIsRejected() {
        try {
            new KickOutRequest(1L, "p", "  ");
            fail("没有幂等键就无法去重，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("requestId"));
        }
    }

    @Test
    public void replyReasonCannotBeBlank() {
        try {
            new KickOutReply(false, "");
            fail("reason 是机器可读结论，不能为空");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("reason"));
        }
    }

    /** 造一个「版本对、userId 对、prompt 长度伪造」的载荷。 */
    private static byte[] headerWithPromptLength(int promptLength) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(32);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(KickOutCodec.VERSION);
            out.writeLong(1L);
            out.writeInt(promptLength);
            out.write("abc".getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return buffer.toByteArray();
    }
}
