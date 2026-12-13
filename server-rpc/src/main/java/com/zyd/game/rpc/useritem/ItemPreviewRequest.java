package com.zyd.game.rpc.useritem;

import java.util.List;

/** 一次发放预览请求；不含 commandId，也不产生任何资产副作用。 */
public record ItemPreviewRequest(long userId, String reason, List<Row> items) {

    public static final int MAX_ITEMS = ItemGrantRequest.MAX_ITEMS;

    public record Row(String type, int defineId, long amount) {
    }
}
