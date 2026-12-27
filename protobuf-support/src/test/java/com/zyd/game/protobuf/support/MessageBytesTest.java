package com.zyd.game.protobuf.support;

import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@link MessageBytes} 的验收：真实 protobuf 往返、null、{@link HashMessage} 拒绝与 tryEncode 降级。
 */
public class MessageBytesTest {

    @ClassRule
    public static final TemporaryFolder TMP = new TemporaryFolder();

    @BeforeClass
    public static void loadFixture() throws Exception {
        Path dir = ProtoFixture.write(TMP.newFolder("proto").toPath());
        ProtoFixture.loadIntoPools(dir);
    }

    @Test
    public void encodesAndDecodesRealProtobufRoundTrip() {
        ProtobufMessage original = ProtobufMessage.create(ProtoFixture.OUTER_CLASS)
                .putInt("num", 123)
                .putString("text", "中文")
                .putInt("kind", 2)
                .putIntArray("nums", new int[]{7, 8})
                .putMessage("inner", ProtobufMessage.create(ProtoFixture.INNER_CLASS).putInt("id", 9));

        byte[] wire = MessageBytes.encode(original);
        assertEquals(original.getSerializedSize(), wire.length);

        ProtobufMessage parsed = MessageBytes.decode(ProtoFixture.OUTER_CLASS, wire);
        assertEquals(123, parsed.getInt("num"));
        assertEquals("中文", parsed.getString("text"));
        assertEquals(2, parsed.getInt("kind"));
        assertEquals(2, parsed.getList("nums").size());
        assertEquals(9, parsed.getProtobufMessage("inner").getInt("id"));

        // 指定偏移/长度与整段解析结果一致
        byte[] padded = new byte[wire.length + 4];
        System.arraycopy(wire, 0, padded, 2, wire.length);
        ProtobufMessage sliced = MessageBytes.decode(ProtoFixture.OUTER_CLASS, padded, 2, wire.length);
        assertEquals(123, sliced.getInt("num"));
    }

    @Test
    public void encodeNullReturnsNull() {
        assertNull(MessageBytes.encode(null));
    }

    @Test
    public void encodeRejectsHashMessage() {
        Message hash = Message.create().putString("k", "v");
        assertThrows(UnsupportedOperationException.class, () -> MessageBytes.encode(hash));
    }

    @Test
    public void tryEncodeDegradesOnlyForUnsupportedMessages() {
        assertTrue(MessageBytes.tryEncode(null).isEmpty());
        assertTrue(MessageBytes.tryEncode(Message.create().putInt("k", 1)).isEmpty());

        Optional<byte[]> encoded = MessageBytes.tryEncode(
                ProtobufMessage.create(ProtoFixture.OUTER_CLASS).putInt("num", 5));
        assertTrue(encoded.isPresent());
        assertEquals(5, MessageBytes.decode(ProtoFixture.OUTER_CLASS, encoded.get()).getInt("num"));

        // assertArrayEquals 防止未来误把空数组当合法编码
        assertFalse(encoded.get().length == 0);
        assertArrayEquals(MessageBytes.encode(
                ProtobufMessage.create(ProtoFixture.OUTER_CLASS).putInt("num", 5)), encoded.get());
    }
}
