package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.MsgSeqGenerator;

/**
 * 默认消息序号生成器，始终返回0（不启用序号校验）
 */
public class DefaultMsgSeqGenerator extends MsgSeqGenerator {

    public static final DefaultMsgSeqGenerator instance = new DefaultMsgSeqGenerator();

    private DefaultMsgSeqGenerator() {
    }

    @Override
    public int nextMsgSeq(Session session) {
        return 0;
    }

}