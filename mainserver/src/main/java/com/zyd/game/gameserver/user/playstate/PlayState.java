package com.zyd.game.gameserver.user.playstate;

import java.util.HashMap;
import java.util.Map;

/**
 * <b>玩家状态（封禁类）</b>：目前只有"正常 / 冻结 / 禁言"三种。
 *
 * <p><b>为什么 {@code id} 要逐字保留（0 / 1 / 3）</b>：它写在数据库 {@code UserPlayState.PlayState}
 * 列里，也被 GM 后台按数字下发。改一个数字等于让线上已有的封禁记录变成另一种状态，
 * 或者变成 {@code null}（{@link #getPlayerState(int)} 查不到时返回 {@code null}，不抛）。
 *
 * <p><b>优先级</b>：数值越大越优先（{@code 200 > 100 > 0}），用于"多个状态同时生效时展示哪一个"。
 * 当前平台内没有比较优先级的调用点，但它是外部实现的口径，删掉会让人以为"随便选一个"。
 *
 * <p><b>并发</b>：枚举，天然不可变。
 */
public enum PlayState {

    /** 正常（占位，数据库里一般不存这一行）。 */
    PLAYER_NORMAL(0, "正常", 0),

    /** 冻结：登录时直接拒绝。 */
    FREEZE(1, "冻结", 200),

    /** 禁言：可登录，但不能发言。 */
    FORBIDDEN_CHAT(3, "禁言", 100),
    ;

    private static final Map<Integer, PlayState> BY_ID = new HashMap<Integer, PlayState>(values().length);

    static {
        for (PlayState state : values()) {
            BY_ID.put(state.getId(), state);
        }
    }

    private final int id;

    private final String description;

    private final int priority;

    PlayState(int id, String description, int priority) {
        this.id = id;
        this.description = description;
        this.priority = priority;
    }

    public int getId() {
        return id;
    }

    public String getDescription() {
        return description;
    }

    public int getPriority() {
        return priority;
    }

    public boolean isHigherPriorityThan(PlayState other) {
        return priority > other.priority;
    }

    public boolean isLowerPriorityThan(PlayState other) {
        return priority < other.priority;
    }

    /** 按数据库里的数字取状态；<b>未知 id 返回 {@code null}</b>（不抛 —— 库里有历史脏值）。 */
    public static PlayState getPlayerState(int id) {
        return BY_ID.get(id);
    }
}
