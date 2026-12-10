package com.zyd.game.gameserver.log;

import com.zyd.game.base.util.Templates;

import java.util.Collections;
import java.util.function.Function;

abstract class SqlSupplier implements Function<Object, String> {
	private final String sql;
	private final String variableName;

	public SqlSupplier(String sql, String variableName) {
		this.sql = sql;
		this.variableName = variableName;
	}

	@Override
	final public String apply(Object t) {
		return Templates.render(sql, Collections.singletonMap(variableName, toString(t)));
	}

	abstract protected String toString(Object t);
}
