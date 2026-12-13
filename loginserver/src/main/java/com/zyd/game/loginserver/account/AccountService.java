package com.zyd.game.loginserver.account;

import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;

/** 账号与用户的内部契约端口；网关不直接读写账号/用户分片库。 */
public interface AccountService {

    AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount);

    UserResolveReply resolveOrCreateUser(UserResolveRequest request);
}
