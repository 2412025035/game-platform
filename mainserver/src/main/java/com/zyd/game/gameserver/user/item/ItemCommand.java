package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.zyd.game.misc.item.ItemType;

/**
 * <b>一条物品命令</b>：身份（commandId）+ 目标用户 + 原因 + 带符号的增量。
 *
 * <p>它是审计流水与命令记录<b>共用</b>的输入：流水记「改了什么」，命令记录记「做过没有、结论是什么」。
 * 两者都不负责余额 —— 余额永远在 {@code user_item}。
 *
 * @param commandId 幂等键（持久业务标识，不是一次 RPC 的 traceId）
 * @param userId    目标用户
 * @param reason    变更原因（{@code ItemChangeReason}）；负数必须能解释，所以必填
 * @param deltas    增量；同一条命令里 (类型, 定义 id) 不能重复
 */
public record ItemCommand(String commandId, long userId, String reason, List<Delta> deltas) {

    public ItemCommand {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空：没有它就无法判重放");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空：负数余额必须能解释是哪条命令造成的");
        }
        if (deltas == null || deltas.isEmpty()) {
            throw new IllegalArgumentException("一条命令至少一个增量");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Delta delta : deltas) {
            if (delta == null) {
                throw new IllegalArgumentException("增量不能为 null");
            }
            String key = delta.type().storageName() + "|" + delta.defineId();
            if (!seen.add(key)) {
                throw new IllegalArgumentException("同一条命令里「" + key
                        + "」出现了两次：唯一键会拒绝这条命令，而报错会指向数据库而不是这里");
            }
        }
        deltas = List.copyOf(new ArrayList<>(deltas));
    }

    /**
     * 一条物品增量。
     *
     * @param type     种类
     * @param defineId 定义 id
     * @param delta    增量；<b>不能为 0</b>（0 增量不该产生任何记录）
     */
    public record Delta(ItemType type, int defineId, long delta) {

        public Delta {
            if (type == null) {
                throw new IllegalArgumentException("物品类型不能为空");
            }
            if (defineId <= 0) {
                throw new IllegalArgumentException("定义 id 必须为正：" + defineId);
            }
            if (delta == 0) {
                throw new IllegalArgumentException("增量不能为 0：不产生记录的命令不该落库");
            }
        }
    }
}
