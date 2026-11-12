package com.zyd.game.rpc.crossserver;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.function.Function;

import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 用例契约的编解码与本地实现（{@code int} = 4 字节大端）。
 *
 * <p>格式刻意选最土的：要证明的是「契约层不绑定编解码」，真实契约换成 protobuf 只改这个类。
 */
final class CrossCalcCodec {

    static final Map<String, PeerMethodCodec> ALL = Map.of(
            "add", codec(
                    arguments -> ints((Integer) arguments[0], (Integer) arguments[1]),
                    payload -> new Object[] {intAt(payload, 0), intAt(payload, 1)},
                    result -> ints((Integer) result),
                    payload -> intAt(payload, 0)),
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

    private CrossCalcCodec() {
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

    /** 服务端的本地实现：纯业务，不认识网络，也拿不到路由。 */
    static final class Impl implements CrossCalcContract {

        private final java.util.concurrent.atomic.AtomicInteger adds =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public int add(int left, int right) {
            adds.incrementAndGet();
            return left + right;
        }

        /** 被调用次数：用例用它证明「路由拒绝时业务没被执行」。 */
        int adds() {
            return adds.get();
        }

        @Override
        public int boom() {
            throw new IllegalStateException("业务失败");
        }

        @Override
        public int rejected() {
            throw new PeerCallRejectedException("NO_ROUTE", "该服在本版本被排除");
        }
    }
}
