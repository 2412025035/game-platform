package com.zyd.game.gameserver.log;

import java.text.SimpleDateFormat;
import java.util.Date;

public class DateSqlSupplier extends SqlSupplier {

	private static final ThreadLocal<SimpleDateFormat> sdf = new ThreadLocal<SimpleDateFormat>() {
		@Override
		protected SimpleDateFormat initialValue() {
			return new SimpleDateFormat("yyyyMMdd");
		}
	};

	private final String format;

	public DateSqlSupplier(String sql, String variableName, String format) {
		super(sql, variableName);
		this.format = format;
	}

	@Override
	protected String toString(Object t) {
		Date date = (Date) t;
		return String.format(format, sdf.get().format(date));
	}

}
