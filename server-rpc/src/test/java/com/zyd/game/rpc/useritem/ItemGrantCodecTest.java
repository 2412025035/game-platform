package com.zyd.game.rpc.useritem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * 发放载荷的编解码边界（{@code user.item.grant}）。
 *
 * <p>这些断言守的是<b>线格式</b>与<b>解码前的校验</b>。手写二进制最容易出事的不是字段顺序，
 * 而是「解码时不校验长度」：一个伪造的 4 字节长度就能让对端按它分配内存。所以伪造长度、
 * 伪造项数、尾部多余字节各有一条用例。
 *
 * <p>{@code message} 的截断按 <b>UTF-8 字节</b>算：按 char 截会把汉字切半，产出非法 UTF-8，
 * 而对端拿到的正是「给人看的拒绝原因」—— 那条用例专门验这件事。
 *
 * <p><b>JUnit 4.12</b>：本模块的测试依赖是 4.12（父 pom 统一下发），没有 {@code assertThrows}，
 * 所以期望异常用「try + fail」写法。
 */
public class ItemGrantCodecTest {

    private final ItemGrantCodec codec = new ItemGrantCodec();

    private static ItemGrantRequest request() {
        return new ItemGrantRequest("GM20261126001", 10086L, "GM_GRANT", "alice",
                List.of(new ItemGrantRequest.Row("currency", 1, 500L),
                        new ItemGrantRequest.Row("prop", 42, 3L)), null);
    }

    @Test
    public void roundTripsRequest() {
        ItemGrantRequest original = request();

        Object[] decoded = codec.decodeRequest(codec.encodeRequest(new Object[] {original}));

        assertEquals(1, decoded.length);
        assertEquals("命令身份、操作员或物品在往返中被改了", original, decoded[0]);
    }

    @Test
    public void roundTripsRequestWithConfirmation() {
        // v2：审批冻结的上下文必须逐字段往返（投递路径、实例、修订、定义摘要、是否复核）。
        ItemGrantRequest original = new ItemGrantRequest("GM20261126001", 10086L, "GM_GRANT", "alice",
                List.of(new ItemGrantRequest.Row("currency", 1, 500L)),
                new ItemGrantConfirmation(ItemGrantRequest.PATH_INVENTORY, "inst-1", 42L, "def-digest", true));

        Object[] decoded = codec.decodeRequest(codec.encodeRequest(new Object[] {original}));

        assertEquals(original, decoded[0]);
        assertEquals("带确认上下文的请求必须是 v2",
                ItemGrantCodec.VERSION_WITH_CONFIRMATION, codec.encodeRequest(new Object[] {original})[0]);
    }

    @Test
    public void retryConfirmationRoundTripsWithFreshnessOff() {
        ItemGrantRequest original = new ItemGrantRequest("GM20261126002", 7L, "GM_GRANT", "",
                List.of(new ItemGrantRequest.Row("prop", 42, 1L)),
                ItemGrantConfirmation.retry(ItemGrantRequest.PATH_MAIL));

        Object[] decoded = codec.decodeRequest(codec.encodeRequest(new Object[] {original}));

        ItemGrantRequest roundTripped = (ItemGrantRequest) decoded[0];
        assertEquals(ItemGrantRequest.PATH_MAIL, roundTripped.confirmation().deliveryPath());
        assertFalse("重试不再复核新鲜度", roundTripped.confirmation().checkFreshness());
    }

    @Test
    public void roundTripsReply() {
        ItemGrantReply original = new ItemGrantReply("GM20261126001",
                ItemGrantReply.OUTCOME_COMMITTED, "SUCCESS", "", 43L);

        ItemGrantReply decoded = (ItemGrantReply) codec.decodeReply(codec.encodeReply(original));

        assertEquals(original, decoded);
        assertEquals(43L, decoded.revision());
    }

    @Test
    public void rejectsReplyWithOldVersion() {
        // 应答线格式已整体升级，不保留旧版本兼容：旧版本号必须明确拒绝。
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemGrantCodec.VERSION);
            writeString(out, "cmd-old");
            writeString(out, ItemGrantReply.OUTCOME_COMMITTED);
            writeString(out, "SUCCESS");
            writeString(out, "");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        try {
            codec.decodeReply(buffer.toByteArray());
            fail("旧版本应答必须拒绝，不能静默解出错值");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到版本，实际：" + e.getMessage(), e.getMessage().contains("版本"));
        }
    }

    @Test
    public void emptyMessageRoundTripsAsEmptyString() {
        // 成功应答的 message 是空串；null 也要能编码（否则服务端得先判空才能回成功）。
        ItemGrantReply decoded = (ItemGrantReply) codec.decodeReply(codec.encodeReply(
                new ItemGrantReply("cmd-1", ItemGrantReply.OUTCOME_COMMITTED, "SUCCESS", null, 0L)));

        assertEquals("", decoded.message());
    }

    @Test
    public void rejectsUnknownVersion() {
        byte[] payload = codec.encodeRequest(new Object[] {request()});
        payload[0] = 99;

        try {
            codec.decodeRequest(payload);
            fail("版本不同必须报错，否则两端字段顺序不一致时会静默解出错值");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到版本，实际：" + e.getMessage(), e.getMessage().contains("版本"));
        }
    }

    @Test
    public void rejectsForgedStringLengthBeforeAllocating() {
        // 版本 + 一个伪造的 1MB 长度，后面没有字节：必须在 new byte[len] 之前拦住。
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemGrantCodec.VERSION);
            out.writeInt(1_000_000);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("伪造长度必须报错：不校验就会按它分配内存");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要指出是 commandId 的长度，实际：" + e.getMessage(),
                    e.getMessage().contains("commandId") && e.getMessage().contains("长度"));
        }
    }

    @Test
    public void rejectsForgedItemCountBeforeAllocating() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemGrantCodec.VERSION);
            writeString(out, "cmd-1");
            out.writeLong(7L);
            writeString(out, "GM_GRANT");
            writeString(out, "alice");
            out.writeInt(ItemGrantRequest.MAX_ITEMS + 1);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("项数超上限必须报错：不校验就会按伪造数量建列表");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到项数上限，实际：" + e.getMessage(),
                    e.getMessage().contains("项数") && e.getMessage().contains("上限"));
        }
    }

    @Test
    public void rejectsZeroItemCount() {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(ItemGrantCodec.VERSION);
            writeString(out, "cmd-1");
            out.writeLong(7L);
            writeString(out, "GM_GRANT");
            writeString(out, "alice");
            out.writeInt(0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }

        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("空命令不该能通过解码：它只会在服务端白走一趟校验");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
    }

    @Test
    public void rejectsTruncatedPayload() {
        byte[] payload = codec.encodeRequest(new Object[] {request()});

        try {
            codec.decodeRequest(Arrays.copyOf(payload, payload.length - 3));
            fail("截断的载荷必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到截断，实际：" + e.getMessage(), e.getMessage().contains("截断"));
        }
    }

    @Test
    public void rejectsTrailingBytes() {
        byte[] payload = codec.encodeRequest(new Object[] {request()});
        byte[] longer = Arrays.copyOf(payload, payload.length + 1);

        try {
            codec.decodeRequest(longer);
            fail("尾部多余字节说明两端版本不一致，必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到尾部，实际：" + e.getMessage(), e.getMessage().contains("尾部"));
        }
    }

    @Test
    public void rejectsTooManyItemsOnEncode() {
        List<ItemGrantRequest.Row> rows = new ArrayList<>();
        for (int i = 0; i <= ItemGrantRequest.MAX_ITEMS; i++) {
            rows.add(new ItemGrantRequest.Row("currency", i + 1, 1L));
        }

        try {
            codec.encodeRequest(new Object[] {new ItemGrantRequest("cmd-1", 1L, "GM_GRANT", "",
                    rows, null)});
            fail("超过项数上限必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
    }

    @Test
    public void rejectsOversizedCommandIdOnEncode() {
        String tooLong = "c".repeat(ItemGrantRequest.MAX_COMMAND_ID_BYTES + 1);

        try {
            codec.encodeRequest(new Object[] {new ItemGrantRequest(tooLong, 1L, "GM_GRANT", "",
                    List.of(new ItemGrantRequest.Row("currency", 1, 1L)), null)});
            fail("超长 commandId 必须在编码端拒绝，而不是让对端按长度前缀解出错值");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要指出字段名，实际：" + e.getMessage(),
                    e.getMessage().contains("commandId"));
        }
    }

    @Test
    public void truncatesLongMessageOnUtf8Boundary() {
        // 400 个汉字 = 1200 字节；512 字节上限内只能放 170 个（510 字节），
        // 171 个是 513 字节 —— 按 char 截断会得到 512 个 char 里的半个汉字。
        String message = "超".repeat(400);

        ItemGrantReply decoded = (ItemGrantReply) codec.decodeReply(codec.encodeReply(
                new ItemGrantReply("cmd-1", ItemGrantReply.OUTCOME_REJECTED, "EXCEED_LIMIT", message, 0L)));

        byte[] bytes = decoded.message().getBytes(StandardCharsets.UTF_8);
        assertTrue("截断后不该超过上限：" + bytes.length, bytes.length <= 512);
        assertEquals("应按 UTF-8 字节退到字符边界（512/3 = 170 个汉字）", "超".repeat(170), decoded.message());
        assertFalse("截断不能产出替换字符（那说明汉字被切半了）",
                decoded.message().contains("\uFFFD"));
        assertTrue("截断后仍应是原消息的前缀", message.startsWith(decoded.message()));
    }

    @Test
    public void rejectsWrongArgumentType() {
        try {
            codec.encodeRequest(new Object[] {"not a request"});
            fail("类型不对必须拒绝，而不是编码成空字段");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("ItemGrantRequest"));
        }
    }

    @Test
    public void operationNameAndCodecTableAreDerivedFromContract() {
        // 手写操作名拼错也编译通过，而对端只会回 UNSUPPORTED（看起来像没部署）。
        assertEquals("user.item.grant", UserItemCalls.OPERATION_GRANT);
        assertEquals("user.item.snapshot", UserItemCalls.OPERATION);
        assertTrue(UserItemCalls.grantCodecs().containsKey(UserItemCalls.METHOD_GRANT));
        assertFalse("bind 要求 codec 表与契约方法完全一致；把 grant 的 codec 放回快照表会让绑定直接抛",
                UserItemCalls.codecs().containsKey(UserItemCalls.METHOD_GRANT));
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
