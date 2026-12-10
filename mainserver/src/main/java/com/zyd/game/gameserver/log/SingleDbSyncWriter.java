package com.zyd.game.gameserver.log;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.util.CopyAndClearList;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

public class SingleDbSyncWriter extends AbstractDbAsynWriter {

    private final Supplier<Db> dbSupplier;
    private final String sql;
    private final CopyAndClearList<Object[]> bufferedParamsList;

    public SingleDbSyncWriter(String name, long periodMS, int sizeTriggerFlush, Supplier<Db> dbSupplier, String sql) {
        this(name, periodMS, sizeTriggerFlush, dbSupplier, sql, 100, 100000);
    }

    public SingleDbSyncWriter(String name, long periodMS, int sizeTriggerFlush, Supplier<Db> dbSupplier, String sql, int initCapacity, int shrinkSize) {
        super(name, periodMS, sizeTriggerFlush);
        this.dbSupplier = dbSupplier;
        this.sql = sql;
        Objects.requireNonNull(sql);
        Objects.requireNonNull(dbSupplier);
        Objects.requireNonNull(dbSupplier.get());
        this.bufferedParamsList = new CopyAndClearList<>(initCapacity, shrinkSize);
    }

    @Override
    protected void flushInner() {
        List<Object[]> paramList = bufferedParamsList.getCopyListAndClear();
        if (paramList == null || paramList.isEmpty()) {
            return;
        }
        Db dbCommands = dbSupplier.get();
        Objects.requireNonNull(dbCommands);
        dbCommands.executeCommand(sql, paramList);
    }

    public void addParams(Object[] params) {
        if (params == null) {
            return;
        }
        bufferedParamsList.add(params);
    }

    public void addParamsList(List<Object[]> paramsList) {
        if (paramsList == null || paramsList.isEmpty()) {
            return;
        }
        bufferedParamsList.addAll(paramsList);
    }
}
