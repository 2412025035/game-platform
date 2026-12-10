package com.zyd.game.gameserver.user.job;

import com.zyd.game.gameserver.user.*;

import java.util.function.Consumer;

/** 不可丢的用户作业（会话已关闭但数据未落的收尾动作用它）。 */
public class SimpleCannotDropLocalUserJob implements LocalUserJob {
    private final Consumer<User> userConsumer;

    public SimpleCannotDropLocalUserJob(Consumer<User> userConsumer) {
        this.userConsumer = userConsumer;
    }

    @Override
    public void accept(User user) {
        this.userConsumer.accept(user);
    }

    @Override
    public boolean canDrop() {
        return false;
    }
}
