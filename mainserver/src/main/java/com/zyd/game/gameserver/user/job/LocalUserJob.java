package com.zyd.game.gameserver.user.job;

import com.zyd.game.gameserver.user.*;

/** 跑在「某个用户」上下文里的作业（可丢/不可丢由 {@link #canDrop()} 表达）。 */
public interface LocalUserJob {
    void accept(User user);

    boolean canDrop();
}
