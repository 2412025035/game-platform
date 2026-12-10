package com.zyd.game.gameserver.log;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.util.CopyAndClearList;

import java.util.List;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

public class ShardingDbTableWriter extends AbstractDbAsynWriter {

	private final Function<Object, Db> dbSupplier;
	private final Function<Object, String> executeSqlSupplier;
	private final Function<Object, String> createTableSqlSupplier;
	private final ConcurrentHashMap<Db, ConcurrentHashMap<String, BufferedParamsList>> bufferedParamsListMap = new ConcurrentHashMap<>();
	private final int initCapacity;
	private final int shrinkSize;

	public ShardingDbTableWriter(String name, long periodMS, int sizeTriggerFlush, Function<Object, Db> dbSupplier,
			Function<Object, String> executeSqlSupplier, Function<Object, String> createTableSqlSupplier) {
		this(name, periodMS, sizeTriggerFlush, dbSupplier, executeSqlSupplier, createTableSqlSupplier, 100, 100000);
	}

	public ShardingDbTableWriter(String name, long periodMS, int sizeTriggerFlush, Function<Object, Db> dbSupplier,
			Function<Object, String> executeSqlSupplier, Function<Object, String> createTableSqlSupplier, int initCapacity, int shrinkSize) {
		super(name, periodMS, sizeTriggerFlush);
		this.dbSupplier = dbSupplier;
		this.executeSqlSupplier = executeSqlSupplier;
		this.createTableSqlSupplier = createTableSqlSupplier;
		this.initCapacity = initCapacity;
		this.shrinkSize = shrinkSize;
	}

	@Override
	protected void flushInner() {
		for (Entry<Db, ConcurrentHashMap<String, BufferedParamsList>> e : bufferedParamsListMap.entrySet()) {
			Db dbCommands = e.getKey();
			for (Entry<String, BufferedParamsList> ee : e.getValue().entrySet()) {
				String executeSql = ee.getKey();
				BufferedParamsList bufferedParamsList = ee.getValue();
				if (!bufferedParamsList.hasCreatedTable.get()) {// 不CAS，因为可能会执行失败。
					String createTableSql = bufferedParamsList.createTableSql;
					dbCommands.executeCommand(createTableSql);
					bufferedParamsList.hasCreatedTable.set(true);// 此处才设置为true，如果前面执行出现异常，下次可以继续尝试建表
				}
				List<Object[]> paramList = bufferedParamsList.bufferedList.getCopyListAndClear();
				if (paramList == null || paramList.isEmpty()) {
					continue;
				}
				dbCommands.executeCommand(executeSql, paramList);
			}
		}
	}

	public void addParams(Object dbShardingObject, Object tableShardingObject, Object[] params) {
		if (params == null) {
			return;
		}
		Db dbCommands = dbSupplier.apply(dbShardingObject);
		Objects.requireNonNull(dbCommands);
		String sql = executeSqlSupplier.apply(tableShardingObject);
		Objects.requireNonNull(sql);
		CopyAndClearList<Object[]> bufferedParamsList = getBufferedParamsList(dbCommands, sql, tableShardingObject);
		bufferedParamsList.add(params);
		this.count(1);
	}

	public void addParamsList(Object dbShardingObject, Object tableShardingObject, List<Object[]> paramsList) {
		if (paramsList == null || paramsList.isEmpty()) {
			return;
		}
		Db dbCommands = dbSupplier.apply(dbShardingObject);
		Objects.requireNonNull(dbCommands);
		String sql = executeSqlSupplier.apply(tableShardingObject);
		Objects.requireNonNull(sql);
		CopyAndClearList<Object[]> bufferedParamsList = getBufferedParamsList(dbCommands, sql, tableShardingObject);
		bufferedParamsList.addAll(paramsList);
		this.count(paramsList.size());
	}

	private CopyAndClearList<Object[]> getBufferedParamsList(Db dbCommands, String sql, Object tableShardingObject) {
		ConcurrentHashMap<String, BufferedParamsList> sqlBufferedParamsListMap = bufferedParamsListMap.get(dbCommands);
		if (sqlBufferedParamsListMap == null) {
			sqlBufferedParamsListMap = new ConcurrentHashMap<>();
			ConcurrentHashMap<String, BufferedParamsList> oldMap = bufferedParamsListMap.putIfAbsent(dbCommands, sqlBufferedParamsListMap);
			if (oldMap != null) {
				sqlBufferedParamsListMap = oldMap;
			}
		}
		BufferedParamsList bufferedParamsList = sqlBufferedParamsListMap.get(sql);
		if (bufferedParamsList == null) {
			String createTableSql = createTableSqlSupplier.apply(tableShardingObject);
			bufferedParamsList = new BufferedParamsList(createTableSql, new CopyAndClearList<>(initCapacity, shrinkSize));
			BufferedParamsList oldParamsList = sqlBufferedParamsListMap.putIfAbsent(sql, bufferedParamsList);
			if (oldParamsList != null) {
				bufferedParamsList = oldParamsList;
			}
		}
		return bufferedParamsList.bufferedList;
	}

	private static class BufferedParamsList {
		public final String createTableSql;
		public final AtomicBoolean hasCreatedTable = new AtomicBoolean(false);
		public final CopyAndClearList<Object[]> bufferedList;

		public BufferedParamsList(String createTableSql, CopyAndClearList<Object[]> bufferedList) {
			super();
			this.createTableSql = createTableSql;
			this.bufferedList = bufferedList;
		}
	}

}
