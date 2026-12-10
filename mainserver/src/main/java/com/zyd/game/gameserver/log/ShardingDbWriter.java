package com.zyd.game.gameserver.log;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.util.CopyAndClearList;

import java.util.List;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

public class ShardingDbWriter extends AbstractDbAsynWriter implements ShardingDbWriterOperator {

	private final Function<Object, Db> dbSupplier;
	private final String sql;
	private final ConcurrentHashMap<Db, CopyAndClearList<Object[]>> bufferedParamsListMap = new ConcurrentHashMap<>();
	private final int initCapacity;
	private final int shrinkSize;

	public ShardingDbWriter(String name, long periodMS, int sizeTriggerFlush, Function<Object, Db> dbSupplier, String sql) {
		this(name, periodMS, sizeTriggerFlush, dbSupplier, sql, 100, 100000);
	}

	public ShardingDbWriter(String name, long periodMS, int sizeTriggerFlush, Function<Object, Db> dbSupplier, String sql, int initCapacity,
			int shrinkSize) {
		super(name, periodMS, sizeTriggerFlush);
		this.dbSupplier = dbSupplier;
		this.sql = sql;
		this.initCapacity = initCapacity;
		this.shrinkSize = shrinkSize;
	}

	@Override
	protected void flushInner() {
		for (Entry<Db, CopyAndClearList<Object[]>> e : bufferedParamsListMap.entrySet()) {
			Db dbCommands = e.getKey();
			List<Object[]> paramList = e.getValue().getCopyListAndClear();
			if (paramList == null || paramList.isEmpty()) {
				continue;
			}
			dbCommands.executeCommand(sql, paramList);
		}
	}

    @Override
	public void addParams(Object shardingObject, Object[] params) {
		if (params == null) {
			return;
		}
		Db dbCommands = dbSupplier.apply(shardingObject);
		Objects.requireNonNull(dbCommands);
		CopyAndClearList<Object[]> bufferedParamsList = getBufferedParamsList(dbCommands);
		bufferedParamsList.add(params);
		this.count(1);
	}

    @Override
	public void addParamsList(Object shardingObject, List<Object[]> paramsList) {
		if (paramsList == null || paramsList.isEmpty()) {
			return;
		}
		Db dbCommands = dbSupplier.apply(shardingObject);
		Objects.requireNonNull(dbCommands);
		CopyAndClearList<Object[]> bufferedParamsList = getBufferedParamsList(dbCommands);
		bufferedParamsList.addAll(paramsList);
		this.count(paramsList.size());
	}

	private CopyAndClearList<Object[]> getBufferedParamsList(Db dbCommands) {
		CopyAndClearList<Object[]> paramsList = bufferedParamsListMap.get(dbCommands);
		if (paramsList == null) {
			paramsList = new CopyAndClearList<>(initCapacity, shrinkSize);
			CopyAndClearList<Object[]> oldParamsList = bufferedParamsListMap.putIfAbsent(dbCommands, paramsList);
			if (oldParamsList != null) {
				paramsList = oldParamsList;
			}
		}
		return paramsList;
	}

}
