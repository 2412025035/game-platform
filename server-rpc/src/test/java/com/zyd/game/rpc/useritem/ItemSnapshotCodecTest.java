package com.zyd.game.rpc.useritem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.item.ItemType;

/**
 * 快照载荷的编解码边界。
 *
 * <p>这些断言守的是<b>线格式</b>：两端可以各自重构代码，但这几段字节的形状不能变。
 * 手写二进制最容易出事的不是字段顺序，而是「解码时不校验长度」——
 * 一个伪造的 4 字节长度就能让对端按它分配内存。
 *
 * <p><b>JUnit 4.12</b>：本模块的测试依赖是 4.12（父 pom 统一下发），没有 {@code assertThrows}，
 * 所以期望异常用「try + fail」写法。
 */
public class ItemSnapshotCodecTest {

    private final ItemSnapshotCodec codec = new ItemSnapshotCodec();

    @Test
    public void roundTripsRequest() {
        byte[] payload = codec.encodeRequest(new Object[] {new ItemSnapshotRequest(10086L)});

        Object[] decoded = codec.decodeRequest(payload);

        assertEquals(1, decoded.length);
        assertEquals(new ItemSnapshotRequest(10086L), decoded[0]);
    }

    @Test
    public void roundTripsReplyWithBothTypes() {
        ItemSnapshotReply original = new ItemSnapshotReply(7L, ItemSnapshotReply.SOURCE_STORE, 1234567890L,
                null, null, null, null,
                List.of(new ItemSnapshotReply.Row(ItemType.CURRENCY, 1, 500L),
                        new ItemSnapshotReply.Row(ItemType.PROP, 42, 3L)));

        ItemSnapshotReply decoded = (ItemSnapshotReply) codec.decodeReply(codec.encodeReply(original));

        assertEquals("种类或数量在往返中被改了", original, decoded);
    }

    @Test
    public void roundTripsRevisionPresenceAndUserExistence() {
        ItemSnapshotReply original = new ItemSnapshotReply(7L, ItemSnapshotReply.SOURCE_OWNER,
                1234567890L, 42L, ItemSnapshotReply.REVISION_SCOPE_CACHE, false, true,
                List.of(new ItemSnapshotReply.Row(ItemType.CURRENCY, 1, 500L)));

        ItemSnapshotReply decoded = (ItemSnapshotReply) codec.decodeReply(codec.encodeReply(original));

        assertEquals(original, decoded);
        assertEquals(Long.valueOf(42L), decoded.revision());
        assertEquals("cache", decoded.revisionScope());
        assertEquals(Boolean.FALSE, decoded.online());
        assertEquals(Boolean.TRUE, decoded.userExists());
    }

    @Test
    public void unknownDirectoryAndRevisionStayNull() {
        ItemSnapshotReply original = new ItemSnapshotReply(8L, ItemSnapshotReply.SOURCE_STORE, 1L,
                null, null, null, null, List.of());

        ItemSnapshotReply decoded = (ItemSnapshotReply) codec.decodeReply(codec.encodeReply(original));

        assertEquals(original, decoded);
        assertEquals(null, decoded.revision());
        assertEquals(null, decoded.online());
        assertEquals("null 表示未查询，不能在解码时变成 false", null, decoded.userExists());
    }

    @Test
    public void rejectsRevisionWithoutScope() {
        try {
            new ItemSnapshotReply(1L, ItemSnapshotReply.SOURCE_OWNER, 1L, 1L, null,
                    true, true, List.of());
            fail("有 revision 却没有 scope 会把缓存版本误读成持久化修订");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("revisionScope"));
        }
    }

    @Test
    public void roundTripsEmptySnapshot() {
        ItemSnapshotReply original = new ItemSnapshotReply(8L, ItemSnapshotReply.SOURCE_STORE, 1L,
                null, null, null, null, List.of());

        ItemSnapshotReply decoded = (ItemSnapshotReply) codec.decodeReply(codec.encodeReply(original));

        assertTrue("空快照也要能编码：那是「没有物品行」的正常结论", decoded.rows().isEmpty());
    }

    @Test
    public void rejectsLegacyV1Reply() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(bytes)) {
            out.writeByte(1);
            out.writeLong(7L);
            out.writeLong(1234L);
            writeString(out, "store");
            out.writeInt(1);
            writeString(out, "currency");
            out.writeInt(1);
            out.writeLong(500L);
        }

        try {
            codec.decodeReply(bytes.toByteArray());
            fail("v1 应答不再兼容：缺 revision/online/userExists 时宁可响亮失败");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("版本"));
        }
    }

    @Test
    public void rejectsUnknownVersion() {
        byte[] payload = codec.encodeRequest(new Object[] {new ItemSnapshotRequest(1L)});
        payload[0] = 99;
        try {
            codec.decodeRequest(payload);
            fail("版本不同必须报错，否则两端字段顺序不一致时会静默解出错值");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到版本，实际：" + e.getMessage(), e.getMessage().contains("版本"));
        }
    }

    @Test
    public void rejectsTruncatedPayload() {
        byte[] payload = codec.encodeRequest(new Object[] {new ItemSnapshotRequest(1L)});

        try {
            codec.decodeRequest(Arrays.copyOf(payload, payload.length - 2));
            fail("截断的载荷必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
    }

    @Test
    public void rejectsTrailingBytes() {
        byte[] payload = codec.encodeRequest(new Object[] {new ItemSnapshotRequest(1L)});
        byte[] longer = Arrays.copyOf(payload, payload.length + 1);

        try {
            codec.decodeRequest(longer);
            fail("尾部多余字节说明两端版本不一致，必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue("错误消息要提到尾部，实际：" + e.getMessage(), e.getMessage().contains("尾部"));
        }
    }

    @Test
    public void rejectsTooManyRows() {
        List<ItemSnapshotReply.Row> rows = new ArrayList<>();
        for (int i = 0; i <= ItemSnapshotReply.MAX_ROWS; i++) {
            rows.add(new ItemSnapshotReply.Row(ItemType.PROP, i, 1L));
        }
        ItemSnapshotReply tooBig = new ItemSnapshotReply(1L, ItemSnapshotReply.SOURCE_STORE, 1L,
                null, null, null, null, rows);

        // 编码端先拦：对端解码时也会按上限校验，但那已经是在分配内存之前能做的最后一步。
        try {
            codec.encodeReply(tooBig);
            fail("超过行数上限必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
    }

    @Test
    public void rejectsRowWithoutType() {
        ItemSnapshotReply broken = new ItemSnapshotReply(1L, ItemSnapshotReply.SOURCE_STORE, 1L,
                null, null, null, null, List.of(new ItemSnapshotReply.Row(null, 1, 1L)));

        try {
            codec.encodeReply(broken);
            fail("行缺 type 必须拒绝，不能编码成空种类");
        } catch (IllegalArgumentException expected) {
            assertTrue(true);
        }
    }

    @Test
    public void operationNameIsDerivedFromContract() {
        // 手写操作名拼错也编译通过，而对端只会回 UNSUPPORTED（看起来像没部署）。
        assertEquals("user.item.snapshot", UserItemCalls.OPERATION);
    }

    private static void writeString(java.io.DataOutputStream out, String value) throws java.io.IOException {
        byte[] bytes = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }
}
