package com.zyd.game.rpc.match;

import java.util.List;

/**
 * 凑齐一桌的匹配结果（跨服 {@code ddz-match} → 游戏服，通道 C 可丢通知 {@code match.found} 的负载）。
 *
 * <p><b>为什么不直接推 {@code 2_103}</b>：{@code 2_103} 必须带 {@code roomId}，而房间由
 * {@code ddz-room} 分配；游戏服收到本通知后先以 {@code matchId} 幂等调用 {@code room.create}
 * 拿到房号与路由，再给本地玩家推 {@code 2_103}。
 *
 * @param matchId  桌标识（建房幂等键）
 * @param roomType 房型 id
 * @param linkMode 链路模式：{@code A} = 经游戏服转发（当前唯一实现）；{@code B} 预留给直连网关
 * @param members  桌成员（按 userId 升序，第 0 个是房主）
 */
public record MatchFoundNotice(String matchId, String roomType, String linkMode, List<Member> members) {

    public MatchFoundNotice {
        members = List.copyOf(members);
    }

    /** 桌成员：玩家与其所属区服（结果按区服回各自游戏服）。 */
    public record Member(long userId, int zoneId) {
    }
}
