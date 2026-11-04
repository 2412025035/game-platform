package com.zyd.game.engine.demo.extension;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.extension.Extension;

public class DemoSubExtension extends Extension {

	protected DemoSubExtension(int id) {
		super(id);
	}

	@Override
	public void init() {
		EngineLogger.defaultLog.info("<DemoSubExtension> init()");
	}

	@Override
	public void destroy() {
		EngineLogger.defaultLog.info("<DemoSubExtension> destroy()");
	}

}
