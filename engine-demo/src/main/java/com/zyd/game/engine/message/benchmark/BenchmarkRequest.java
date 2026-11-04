package com.zyd.game.engine.message.benchmark;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

public class BenchmarkRequest {
    private final int byteArrayLen;
    private final byte[] bytearray;

    public BenchmarkRequest(MyByteBuffer input) {
        this.byteArrayLen = input.getInt();
        this.bytearray = input.getByteArray(input.remaining());
    }

    public int getByteArrayLen() {
        return byteArrayLen;
    }

    public byte[] getBytearray() {
        return bytearray;
    }
}
