package com.zyd.game.gameserver.user.job;

import com.zyd.game.gameserver.user.*;

/** 把 {@link LocalUserJob} 包成 {@link Runnable}：执行时重新取在线用户，取不到抛 {@link UserOfflineException}。 */
public class LocalUserJob4User implements Runnable {
    private final Long userId;
    private final LocalUserJob userJob;

    public LocalUserJob4User(Long userId, LocalUserJob userJob) {
        this.userId = userId;
        this.userJob = userJob;
    }

    @Override
    public void run() {
        final User user = UserService.instance.getOnlineUserByUserId(userId);
        if (user != null) {
            userJob.accept(user);
            return;
        }
        throw new UserOfflineException(String.format("user already offline,userId=%d,runnable=%s", userId, userJob));
    }
}
