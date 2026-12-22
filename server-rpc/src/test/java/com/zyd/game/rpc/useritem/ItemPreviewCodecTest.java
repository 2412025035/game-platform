package com.zyd.game.rpc.useritem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * 预览载荷的编解码边界（{@code user.item.preview}）。
 *
 * <p>与 {@link ItemGrantCodecTest} 同一组判据：伪造长度、伪造项数、尾部多余字节都必须在分配内存前拦住；
 * 应答保持 v1，旧 GM 不会因新字段无法解码（预览是独立操作，旧 GM 不会调用它）。
 */
public class ItemPreviewCodecTest {

    private final ItemPreviewCodec codec = new ItemPreviewCodec();

    private static ItemPreviewRequest request() {
        return new ItemPreviewRequest(10086L, "GM_GRANT",
                List.of(new ItemPreviewRequest.Row("currency", 1, 500L),
                        new ItemPreviewRequest.Row("prop", 42, 3L)));
    }

    private static ItemPreviewReply reply() {
        List<ItemPreviewReply.Row> rows = List.of(
                new ItemPreviewReply.Row("currency", 5, 10L, 25L, 5L, 5L, "clamp", 0L,
                        "", 0, 0L, 0L, false, ""),
                new ItemPreviewReply.Row("currency", 6, 3L, 30L, 0L, 3L, "reject", 0L,
                        "", 0, 0L, 0L, true, "达到上限"),
                new ItemPreviewReply.Row("currency", 7, 25L, 28L, 2L, 23L, "convert", 0L,
                        "currency", 1, 2L, 3L, false, ""));
        return new ItemPreviewReply(ItemPreviewReply.OUTCOME_OK, "SUCCESS", "", 10086L, true,
                ItemGrantRequest.PATH_INVENTORY, 1_700_000_000_000L, "inst-1", 42L, "def-digest",
                rows, "");
    }

    @Test
    public void roundTripsRequest() {
        ItemPreviewRequest original = request();

        Object[] decoded = codec.decodeRequest(codec.encodeRequest(new Object[] {original}));

        assertEquals(1, decoded.length);
        assertEquals(original, decoded[0]);
    }

    @Test
    public void roundTripsReplyWithAllRowFields() {
        ItemPreviewReply original = reply();

        ItemPreviewReply decoded = (ItemPreviewReply) codec.decodeReply(codec.encodeReply(original));

        assertEquals(original, decoded);
    }

    @Test
    public void roundTripsOfflineMailReply() {
        ItemPreviewReply original = new ItemPreviewReply(ItemPreviewReply.OUTCOME_OK, "MAIL",
                "离线转邮件", 7L, false, ItemGrantRequest.PATH_MAIL, 1_700_000_000_000L,
                "", 0L, "", List.of(new ItemPreviewReply.Row("currency", 1, 5L, 0L, 0L, 0L,
                        "MAIL", 0L, "", 0, 0L, 0L, false, "")), "领取时再演算");

        ItemPreviewReply decoded = (ItemPreviewReply) codec.decodeReply(codec.encodeReply(original));

        assertEquals(original, decoded);
    }

    @Test
    public void rejectsUnknownVersion() {
        byte[] payload = codec.encodeRequest(new Object[] {request()});
        payload[0] = 99;

        try {
            codec.decodeRequest(payload);
            fail("版本不同必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到版本，实际：" + e.getMessage(), e.getMessage().contains("版本"));
        }
    }

    @Test
    public void rejectsEmptyPayload() {
        try {
            codec.decodeRequest(new byte[0]);
            fail("空载荷必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("空"));
        }
        try {
            codec.decodeReply(null);
            fail("null 载荷必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("空"));
        }
    }

    @Test
    public void rejectsForgedStringLengthBeforeAllocating() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemPreviewCodec.VERSION);
            out.writeLong(1L);
            out.writeInt(1_000_000);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("伪造长度必须在分配前拦住");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到长度，实际：" + e.getMessage(), e.getMessage().contains("长度"));
        }
    }

    @Test
    public void rejectsForgedItemCountBeforeAllocating() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemPreviewCodec.VERSION);
            out.writeLong(1L);
            out.writeInt(0);
            out.writeInt(ItemPreviewRequest.MAX_ITEMS + 1);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("伪造项数必须在分配前拦住");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到项数，实际：" + e.getMessage(), e.getMessage().contains("项数"));
        }
    }

    @Test
    public void rejectsTrailingBytes() {
        byte[] payload = codec.encodeRequest(new Object[] {request()});
        byte[] withTail = new byte[payload.length + 1];
        System.arraycopy(payload, 0, withTail, 0, payload.length);

        try {
            codec.decodeRequest(withTail);
            fail("尾部多余字节必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("尾字节"));
        }
    }

    @Test
    public void rejectsTooManyRowsOnEncode() {
        List<ItemPreviewReply.Row> rows = new ArrayList<>();
        for (int i = 0; i < ItemPreviewRequest.MAX_ITEMS + 1; i++) {
            rows.add(new ItemPreviewReply.Row("currency", i + 1, 1L, 0L, 0L, 0L, "clamp", 0L,
                    "", 0, 0L, 0L, false, ""));
        }
        ItemPreviewReply tooMany = new ItemPreviewReply(ItemPreviewReply.OUTCOME_OK, "SUCCESS", "",
                1L, true, ItemGrantRequest.PATH_INVENTORY, 0L, "", 0L, "", rows, "");

        try {
            codec.encodeReply(tooMany);
            fail("结果行数超上限必须拒绝编码");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("行数"));
        }
    }

    @Test
    public void rejectsEmptyItemList() {
        ItemPreviewRequest empty = new ItemPreviewRequest(1L, "GM_GRANT", List.of());

        try {
            codec.encodeRequest(new Object[] {empty});
            fail("空预览请求不该能编码");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("项数"));
        }
    }

    @Test
    public void rejectsWrongArgumentType() {
        try {
            codec.encodeRequest(new Object[] {"not-a-request"});
            fail("参数类型不对必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("ItemPreviewRequest"));
        }
    }
}
