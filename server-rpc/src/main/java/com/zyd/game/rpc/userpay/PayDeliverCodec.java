package com.zyd.game.rpc.userpay;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * {@link UserPayContract#deliver} 的<b>手写二进制编解码</b>（线格式就是这段代码）。
 *
 * <h2>线格式</h2>
 * <pre>
 * 请求： [byte ver=2][str commandId][str orderId][long userId][int zoneId][str productId]
 *        [long amountCent][str channel][long paidTimeMs][str deliverVia][str itemsText][str payloadDigest]
 * 应答： [byte ver=1][str commandId][str outcome][str resultCode][str message]
 * </pre>
 *
 * <p><b>版本 2</b>（2026-12-14）：请求加了 {@code deliverVia}（发货通道冻结值）。
 * 不兼容改动只在请求侧；应答字段不变，所以应答仍是版本 1。两者<b>各自有版本常量</b>
 * （{@link #REQUEST_VERSION} / {@link #REPLY_VERSION}）：只改请求时不必推进应答版本。
 *
 * <p><b>每一段都先比上限再分配</b>：长度前缀是攻击面，不校验就 {@code new byte[len]}，
 * 一个伪造的 {@code 0x7fffffff} 能让对端分配 2GB。解码还要求<b>没有剩余字节</b>：
 * 多余字节说明两端版本不一致，静默忽略会让新字段永远读成默认值。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class PayDeliverCodec implements PeerMethodCodec {

    /** 请求版本；改请求字段必须 +1，且两端同时上线。 */
    public static final byte REQUEST_VERSION = 2;

    /**
     * 应答版本。
     *
     * <p>与请求版本<b>分开</b>：2026-12-14 请求加了 {@code deliverVia}，应答字段一个都没变。
     * 以前两者共用一个 {@code VERSION} 字节，结果是「只改了请求」也要把应答版本一起推进，
     * 旧端读新应答会报版本不支持 —— 明明字节序列完全一样。
     */
    public static final byte REPLY_VERSION = 1;

    @Override
    public byte[] encodeRequest(Object[] arguments) {
        if (arguments == null || arguments.length != 1 || !(arguments[0] instanceof PayDeliverRequest request)) {
            throw new IllegalArgumentException("deliver 只接受一个 PayDeliverRequest 参数，实际："
                    + (arguments == null ? "null" : arguments.length + " 个参数"));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REQUEST_VERSION);
            PayWire.writeString(out, request.commandId(), PayWire.MAX_COMMAND_ID_BYTES, "commandId");
            PayWire.writeString(out, request.orderId(), PayWire.MAX_ORDER_ID_BYTES, "orderId");
            out.writeLong(request.userId());
            out.writeInt(request.zoneId());
            PayWire.writeString(out, request.productId(), PayWire.MAX_PRODUCT_ID_BYTES, "productId");
            out.writeLong(request.amountCent());
            PayWire.writeString(out, request.channel(), PayWire.MAX_CHANNEL_BYTES, "channel");
            out.writeLong(request.paidTimeMs());
            PayWire.writeString(out, request.deliverVia(), PayWire.MAX_DELIVER_VIA_BYTES, "deliverVia");
            PayWire.writeString(out, request.itemsText(), PayWire.MAX_ITEMS_TEXT_BYTES, "itemsText");
            PayWire.writeString(out, request.payloadDigest(), PayWire.MAX_DIGEST_BYTES, "payloadDigest");
        } catch (IOException e) {
            throw new IllegalStateException("编码支付发货请求失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object[] decodeRequest(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("支付发货请求载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REQUEST_VERSION);
            String commandId = PayWire.readString(in, PayWire.MAX_COMMAND_ID_BYTES, "commandId");
            String orderId = PayWire.readString(in, PayWire.MAX_ORDER_ID_BYTES, "orderId");
            long userId = in.readLong();
            int zoneId = in.readInt();
            String productId = PayWire.readString(in, PayWire.MAX_PRODUCT_ID_BYTES, "productId");
            long amountCent = in.readLong();
            String channel = PayWire.readString(in, PayWire.MAX_CHANNEL_BYTES, "channel");
            long paidTimeMs = in.readLong();
            String deliverVia = PayWire.readString(in, PayWire.MAX_DELIVER_VIA_BYTES, "deliverVia");
            String itemsText = PayWire.readString(in, PayWire.MAX_ITEMS_TEXT_BYTES, "itemsText");
            String payloadDigest = PayWire.readString(in, PayWire.MAX_DIGEST_BYTES, "payloadDigest");
            PayWire.requireNoTrailingBytes(in);
            return new Object[] {new PayDeliverRequest(commandId, orderId, userId, zoneId, productId,
                    amountCent, channel, paidTimeMs, deliverVia, itemsText, payloadDigest)};
        } catch (IOException e) {
            throw new IllegalArgumentException("支付发货请求载荷被截断：" + e.getMessage(), e);
        }
    }

    @Override
    public byte[] encodeReply(Object result) {
        if (!(result instanceof PayDeliverReply reply)) {
            throw new IllegalArgumentException("deliver 的返回值必须是 PayDeliverReply，实际："
                    + (result == null ? "null" : result.getClass().getName()));
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(REPLY_VERSION);
            PayWire.writeString(out, reply.commandId(), PayWire.MAX_COMMAND_ID_BYTES, "commandId");
            PayWire.writeString(out, reply.outcome(), PayWire.MAX_OUTCOME_BYTES, "outcome");
            PayWire.writeString(out, reply.resultCode(), PayWire.MAX_RESULT_CODE_BYTES, "resultCode");
            PayWire.writeString(out, reply.message(), PayWire.MAX_MESSAGE_BYTES, "message");
        } catch (IOException e) {
            throw new IllegalStateException("编码支付发货响应失败（内存流不该抛 IOException）", e);
        }
        return buffer.toByteArray();
    }

    @Override
    public Object decodeReply(byte[] payload) {
        if (payload == null || payload.length == 0) {
            throw new IllegalArgumentException("支付发货响应载荷为空");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            requireVersion(in, REPLY_VERSION);
            String commandId = PayWire.readString(in, PayWire.MAX_COMMAND_ID_BYTES, "commandId");
            String outcome = PayWire.readString(in, PayWire.MAX_OUTCOME_BYTES, "outcome");
            String resultCode = PayWire.readString(in, PayWire.MAX_RESULT_CODE_BYTES, "resultCode");
            String message = PayWire.readString(in, PayWire.MAX_MESSAGE_BYTES, "message");
            PayWire.requireNoTrailingBytes(in);
            return new PayDeliverReply(commandId, outcome, resultCode, message);
        } catch (IOException e) {
            throw new IllegalArgumentException("支付发货响应载荷被截断：" + e.getMessage(), e);
        }
    }

    private static void requireVersion(DataInputStream in, byte expected) throws IOException {
        int version = in.readUnsignedByte();
        if (version != expected) {
            throw new IllegalArgumentException("支付发货载荷版本不支持：" + version + "（本端是 " + expected
                    + "；两端必须同时上线）");
        }
    }
}
