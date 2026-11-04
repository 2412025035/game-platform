package com.zyd.game.engine.message.demo;

import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.MsgSeqGenerator;

public class DemoMsgSeqGenerator extends MsgSeqGenerator {
	
	public static final DemoMsgSeqGenerator instance = new DemoMsgSeqGenerator();

	private DemoMsgSeqGenerator() {
	}

	@Override
	public int nextMsgSeq(Session session) {
		return 0;
	}

}
