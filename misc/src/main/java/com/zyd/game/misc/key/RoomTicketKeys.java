package com.zyd.game.misc.key;

/**
 * <b>一次性房间票据的 Redis 键</b>（路径 B，2026-12-24 新增）。
 *
 * <p><b>与登录票据的键前缀隔离</b>：登录票据走 {@code session:ticket:*}，
 * 房间票据走 {@code roomticket:*}。共用前缀会让两种不同用途的短时凭证互相顶掉或误消费。
 *
 * <p><b>键的构成</b>：{@code roomticket:<nonce>}；值由
 * {@code proto/com/zyd/game/crossserver/ticket/room_ticket.proto} 的 {@code RoomTicket} 序列化而来，
 * 消费方用 {@code GETDEL} 原子取走并删除。nonce 是唯一随机串，因此重放、并发消费
 * 最多只有一个赢家。
 */
public final class RoomTicketKeys {

    /** 一次性房间票据键前缀（值 = RoomTicket 序列化字节）。 */
    public static final String PREFIX = "roomticket";

    private RoomTicketKeys() {
    }

    /** 拼一个票据键；nonce 严禁含冒号或空白（避免键空间混淆）。 */
    public static String key(String nonce) {
        if (nonce == null || nonce.isBlank() || nonce.indexOf(':') >= 0) {
            throw new IllegalArgumentException("票据 nonce 非法：" + nonce);
        }
        return PREFIX + ":" + nonce;
    }
}
