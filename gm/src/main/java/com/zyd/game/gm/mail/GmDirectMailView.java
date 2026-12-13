package com.zyd.game.gm.mail;

import java.util.List;

/** 多收件人逐人结果；整批不是事务，UNKNOWN 必须按原 requestKey + userId 重试。 */
public record GmDirectMailView(String requestKey, long expireAtMs, List<Recipient> results) {

    public record Recipient(long userId, String outcome, long mailId, String message) {
    }
}
