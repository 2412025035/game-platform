package com.zyd.game.rpc.useritem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** 兑换线格式：往返、空侧/超长拒绝，以及伪造长度/项数/尾部字节的内存安全边界。 */
public class ItemExchangeCodecTest {

    private final ItemExchangeCodec codec = new ItemExchangeCodec();

    private static ItemExchangeRequest request() {
        return new ItemExchangeRequest("exchange:20261212:001", 10086L,
                List.of(new ItemExchangeRequest.Row("currency", 1, 100),
                        new ItemExchangeRequest.Row("prop", 10, 2)),
                List.of(new ItemExchangeRequest.Row("currency", 2, 1)));
    }

    @Test
    public void roundTripsRequestAndReply() {
        ItemExchangeRequest original = request();
        ItemExchangeRequest decoded = (ItemExchangeRequest) codec.decodeRequest(
                codec.encodeRequest(new Object[] {original}))[0];
        assertEquals(original, decoded);

        ItemExchangeReply reply = new ItemExchangeReply(original.exchangeId(),
                ItemExchangeReply.OUTCOME_DEDUCTED_ONLY, "SUCCESS", "EXCEED_LIMIT", "按原单号重试");
        ItemExchangeReply decodedReply = (ItemExchangeReply) codec.decodeReply(
                codec.encodeReply(reply));
        assertEquals(reply, decodedReply);
    }

    @Test
    public void nullSideResultsRoundTripAsNull() {
        ItemExchangeReply reply = new ItemExchangeReply("ex-1",
                ItemExchangeReply.OUTCOME_NOT_ENOUGH, "NOT_ENOUGH", null, "不足");
        ItemExchangeReply decoded = (ItemExchangeReply) codec.decodeReply(codec.encodeReply(reply));
        assertEquals("grantResult 为空表示发放未执行，不能变成空串或 SUCCESS",
                null, decoded.grantResult());
        assertNull(decoded.grantResult());
        assertEquals("NOT_ENOUGH", decoded.deductResult());
    }

    @Test
    public void rejectsEmptySideOnEncodeAndDecode() {
        ItemExchangeRequest emptyDeduct = new ItemExchangeRequest("ex-1", 7L, List.of(),
                request().grant());
        try {
            codec.encodeRequest(new Object[] {emptyDeduct});
            fail("空扣减清单不能编码");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("deduct"));
        }

        byte[] payload = rawWithCounts(0, 1);
        try {
            codec.decodeRequest(payload);
            fail("空扣减清单不能通过解码");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("deduct"));
        }
    }

    @Test
    public void rejectsForgedStringLengthBeforeAllocation() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemExchangeCodec.VERSION);
            out.writeInt(1_000_000);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("伪造长度必须在分配前拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("exchangeId"));
        }
    }

    @Test
    public void rejectsForgedItemCountBeforeAllocation() {
        byte[] payload = rawWithCounts(ItemExchangeRequest.MAX_ITEMS + 1, 1);
        try {
            codec.decodeRequest(payload);
            fail("伪造项数必须在创建列表前拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("deduct"));
            assertTrue(e.getMessage(), e.getMessage().contains("上限"));
        }
    }

    @Test
    public void rejectsTruncatedAndTrailingPayload() {
        byte[] encoded = codec.encodeRequest(new Object[] {request()});
        try {
            codec.decodeRequest(Arrays.copyOf(encoded, encoded.length - 2));
            fail("截断载荷必须拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("截断"));
        }
        try {
            codec.decodeRequest(Arrays.copyOf(encoded, encoded.length + 1));
            fail("尾部多余字节必须拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("尾部"));
        }
    }

    @Test
    public void rejectsWrongArgumentTypeAndOversizedExchangeId() {
        try {
            codec.encodeRequest(new Object[] {"not a request"});
            fail("参数类型错误必须拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("ItemExchangeRequest"));
        }

        String tooLong = "x".repeat(ItemExchangeRequest.MAX_EXCHANGE_ID_BYTES + 1);
        ItemExchangeRequest bad = new ItemExchangeRequest(tooLong, 7L,
                request().deduct(), request().grant());
        try {
            codec.encodeRequest(new Object[] {bad});
            fail("超过 62 字符的 exchangeId 会让 :d/:g 超过 CommandId 64");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("exchangeId"));
        }
    }

    @Test
    public void operationNameAndCodecAreDerivedAndIsolated() {
        assertEquals("user.item.exchange", UserItemCalls.OPERATION_EXCHANGE);
        assertTrue(UserItemCalls.exchangeCodecs().containsKey(UserItemCalls.METHOD_EXCHANGE));
        assertTrue("兑换 codec 不能混进 grant 契约表",
                !UserItemCalls.grantCodecs().containsKey(UserItemCalls.METHOD_EXCHANGE));
    }

    /** 版本 + exchangeId + userId + 两个项数；项数非法时不会继续读行。 */
    private static byte[] rawWithCounts(int deductCount, int grantCount) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemExchangeCodec.VERSION);
            writeString(out, "ex-1");
            out.writeLong(7L);
            out.writeInt(deductCount);
            out.writeInt(grantCount);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return buffer.toByteArray();
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
