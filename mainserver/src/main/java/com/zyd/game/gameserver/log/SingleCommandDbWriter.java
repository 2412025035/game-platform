package com.zyd.game.gameserver.log;

import com.zyd.game.gameserver.db.runtime.Db;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

public class SingleCommandDbWriter extends AbstractDbAsynWriter implements ShardingDbWriterOperator {

    private final Function<Object, Db> dbSupplier;
    private final String sql;
    private volatile Object[] contentArr;

    public SingleCommandDbWriter(String name, long periodMS, int sizeTriggerFlush, Function<Object, Db> dbSupplier, String sql) {
        super(name, periodMS, sizeTriggerFlush);
        this.dbSupplier = dbSupplier;
        this.sql = sql;
    }

    @Override
    protected void flushInner() {
        Object[] contentArr = this.contentArr;
        if (contentArr == null) return;
        Object[] paramArr = (Object[]) contentArr[1];
        Db dbCommands = (Db) contentArr[0];
        if (paramArr == null || dbCommands == null) return;
        dbCommands.executeCommand(sql, paramArr);
        this.contentArr = null;
    }

    @Override
    public void addParams(Object shardingObject, Object[] params) {
        if (params == null) {
            return;
        }
        Db dbCommands = dbSupplier.apply(shardingObject);
        Objects.requireNonNull(dbCommands);
        this.contentArr = new Object[]{dbCommands, params};
        this.count(1);
    }

    @Override
    public void addParamsList(Object shardingObject, List<Object[]> paramsList) {
        if (paramsList == null || paramsList.isEmpty()) {
            return;
        }
        Db dbCommands = dbSupplier.apply(shardingObject);
        Objects.requireNonNull(dbCommands);
        this.contentArr = new Object[]{dbCommands, paramsList.get(paramsList.size() - 1)};
        this.count(1);
    }

}
