package com.zyd.game.engine.demo.extension;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.extension.Extension;

public class DemoExtension extends Extension {
	
	final DemoSubExtension sub0 = new DemoSubExtension(0);
	final DemoSubExtension sub1 = new DemoSubExtension(1);
	final DemoSubExtension sub2 = new DemoSubExtension(2);

	protected DemoExtension(int id) {
		super(id);
	}

	@Override
	public void init() {
		EngineLogger.defaultLog.info("<DemoExtension> init()");
	}

	@Override
	public void destroy() {
		EngineLogger.defaultLog.info("<DemoExtension> destroy()");
	}

}
