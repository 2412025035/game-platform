package com.zyd.game.rpc.peer.contract;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import com.zyd.game.rpc.peer.PeerCallRejectedException;

/**
 * 用例契约的编解码与本地实现：<b>线格式就是这几个 lambda</b>。
 *
 * <p>用最土的格式（{@code int} = 4 字节大端，{@code String} = UTF-8）而不是 protobuf，
 * 是为了证明「契约层不绑定编解码」—— 真实契约可以用 {@code .ds} + {@code DynamicMessage}，
 * 换的只是这个类。
 */
final class CalculatorCodec {

    static final Map<String, PeerMethodCodec> ALL = Map.of(
            "add", codec(
                    arguments -> ints((Integer) arguments[0], (Integer) arguments[1]),
                    payload -> new Object[] {intAt(payload, 0), intAt(payload, 1)},
                    result -> ints((Integer) result),
                    payload -> intAt(payload, 0)),
            "echo", codec(
                    arguments -> ((String) arguments[0]).getBytes(StandardCharsets.UTF_8),
                    payload -> new Object[] {new String(payload, StandardCharsets.UTF_8)},
                    result -> ((String) result).getBytes(StandardCharsets.UTF_8),
                    payload -> new String(payload, StandardCharsets.UTF_8)),
            "reset", codec(
                    arguments -> new byte[0],
                    payload -> new Object[0],
                    result -> new byte[0],
                    payload -> null),
            "boom", codec(
                    arguments -> new byte[0],
                    payload -> new Object[0],
                    result -> ints((Integer) result),
                    payload -> intAt(payload, 0)),
            "rejected", codec(
                    arguments -> new byte[0],
                    payload -> new Object[0],
                    result -> ints((Integer) result),
                    payload -> intAt(payload, 0)));

    private CalculatorCodec() {
    }

    static byte[] ints(int... values) {
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * values.length);
        for (int value : values) {
            buffer.putInt(value);
        }
        return buffer.array();
    }

    static int intAt(byte[] payload, int index) {
        return ByteBuffer.wrap(payload).getInt(index * Integer.BYTES);
    }

    private static PeerMethodCodec codec(Function<Object[], byte[]> encodeRequest,
                                         Function<byte[], Object[]> decodeRequest,
                                         Function<Object, byte[]> encodeReply,
                                         Function<byte[], Object> decodeReply) {
        return new PeerMethodCodec() {

            @Override
            public byte[] encodeRequest(Object[] arguments) {
                return encodeRequest.apply(arguments);
            }

            @Override
            public Object[] decodeRequest(byte[] payload) {
                return decodeRequest.apply(payload);
            }

            @Override
            public byte[] encodeReply(Object result) {
                return encodeReply.apply(result);
            }

            @Override
            public Object decodeReply(byte[] payload) {
                return decodeReply.apply(payload);
            }
        };
    }

    /** 服务端的本地实现：纯业务，不认识网络。 */
    static final class Impl implements CalculatorContract {

        private final AtomicInteger resets = new AtomicInteger();

        @Override
        public int add(int left, int right) {
            return left + right;
        }

        @Override
        public String echo(String text) {
            return "echo:" + text;
        }

        @Override
        public void reset() {
            resets.incrementAndGet();
        }

        @Override
        public int boom() {
            throw new IllegalStateException("业务失败");
        }

        @Override
        public int rejected() {
            throw new PeerCallRejectedException("NO_ROUTE", "该服在本版本被排除");
        }

        int resets() {
            return resets.get();
        }
    }
}
