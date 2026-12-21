package com.zyd.game.rpc.userpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;

import org.junit.Test;

/**
 * 支付发货线格式与命令身份：往返、三态、超长、尾部多余字节、伪造长度、未知版本、订单绑定。
 */
public class PayDeliverCodecTest {

    private final PayDeliverCodec codec = new PayDeliverCodec();

    private static PayDeliverRequest request(String commandId) {
        return new PayDeliverRequest(commandId, "ORD-2026-1201", 1001L, 18, "gem_pack_1", 600L,
                "alipay", 1_766_000_000_000L, PayDeliverRequest.VIA_INVENTORY,
                "currency:1:60;prop:7:2", "a".repeat(64));
    }

    @Test
    public void requestShouldRoundTrip() {
        PayDeliverRequest original = request("pay:ORD-2026-1201");

        PayDeliverRequest decoded = (PayDeliverRequest) codec.decodeRequest(
                codec.encodeRequest(new Object[] {original}))[0];

        assertEquals(original, decoded);
    }

    @Test
    public void stepCommandShouldRoundTrip() {
        PayDeliverRequest original = request("pay:ORD-2026-1201:2");

        PayDeliverRequest decoded = (PayDeliverRequest) codec.decodeRequest(
                codec.encodeRequest(new Object[] {original}))[0];

        assertEquals(original, decoded);
    }

    @Test
    public void replyShouldRoundTripInAllThreeStates() {
        for (PayDeliverReply original : new PayDeliverReply[] {
                PayDeliverReply.committed("pay:ORD-1", "OK"),
                PayDeliverReply.committed("pay:ORD-1", "DUPLICATE"),
                PayDeliverReply.rejected("pay:ORD-1", "COMMAND_ID_CONFLICT", "载荷摘要不一致"),
                new PayDeliverReply("pay:ORD-1", PayDeliverReply.OUTCOME_UNKNOWN, "TIMEOUT", "")}) {
            PayDeliverReply decoded = (PayDeliverReply) codec.decodeReply(codec.encodeReply(original));
            assertEquals(original, decoded);
        }
    }

    @Test
    public void commandIdMustBindOrder() {
        try {
            request("pay:ORD-OTHER");
            fail("命令身份必须绑定订单：换 id 重发就绕过了判重");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("必须绑定订单"));
        }
    }

    @Test
    public void commandIdStepMustExtendOrder() {
        try {
            request("pay:ORD-2026-1201x:2");
            fail("分步身份必须是「pay:<orderId>:<步骤>」，不能是别的前缀");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("必须绑定订单"));
        }
    }

    @Test
    public void oversizedItemsTextShouldBeRejectedBeforeWriting() {
        PayDeliverRequest huge = new PayDeliverRequest("pay:ORD-1", "ORD-1", 1L, 1, "p", 1L,
                "alipay", 0L, PayDeliverRequest.VIA_MAIL,
                "x".repeat(PayWire.MAX_ITEMS_TEXT_BYTES + 1), "a".repeat(64));
        try {
            codec.encodeRequest(new Object[] {huge});
            fail("超长附件必须在编码期拒绝：否则对端按长度分配内存");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("itemsText"));
        }
    }

    @Test
    public void trailingBytesShouldBeRejected() {
        byte[] encoded = codec.encodeRequest(new Object[] {request("pay:ORD-2026-1201")});
        byte[] extended = new byte[encoded.length + 1];
        System.arraycopy(encoded, 0, extended, 0, encoded.length);
        try {
            codec.decodeRequest(extended);
            fail("尾部多余字节说明两端版本不一致，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("未消费"));
        }
    }

    @Test
    public void forgedLengthShouldBeRejectedWithoutAllocating() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(PayDeliverCodec.REQUEST_VERSION);
            out.writeInt(Integer.MAX_VALUE);
        }
        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("伪造的长度必须在分配前被拒绝（否则 4 字节就能让对端分配 2GB）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("长度非法"));
        }
    }

    @Test
    public void unknownVersionShouldBeRejected() {
        byte[] payload = codec.encodeRequest(new Object[] {request("pay:ORD-2026-1201")});
        payload[0] = 9;
        try {
            codec.decodeRequest(payload);
            fail("未知版本必须拒绝：两端必须同时上线");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("版本不支持"));
        }
    }

    @Test
    public void deliverViaMustBeOneOfTheFrozenChannels() {
        try {
            new PayDeliverRequest("pay:ORD-1", "ORD-1", 1L, 1, "p", 1L, "alipay", 0L, "GIFT",
                    "currency:1:1", "a".repeat(64));
            fail("未知通道必须拒绝：重试时改变通道会让同一订单发两次不同的东西");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("deliverVia"));
        }
    }

    @Test
    public void sharedDigestMatchesTheRequest() {
        PayDeliverRequest request = new PayDeliverRequest("pay:ORD-1", "ORD-1", 1L, 1, "p", 100L,
                "alipay", 0L, PayDeliverRequest.VIA_INVENTORY, "currency:1:5", "a".repeat(64));

        assertEquals(64, PayPayloads.digest(request).length());
        assertEquals(PayPayloads.digest(request), PayPayloads.digest(request));
        assertTrue(!PayPayloads.digest(request).equals(PayPayloads.sha256Hex("other")));
    }
}
