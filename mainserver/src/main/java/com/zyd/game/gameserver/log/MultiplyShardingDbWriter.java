package com.zyd.game.gameserver.log;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * multiply ShardingObj->writer
 * singleShardingObj size enough flush,time enough not flush
 */
public class MultiplyShardingDbWriter implements DbAsynWriter {
    private final ConcurrentHashMap<Object, ShardingDbWriterOperator> shardingObjectDbasynWriterMap = new ConcurrentHashMap<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Function<Object, ShardingDbWriterOperator> writerCreater;
    private final String name;

    public MultiplyShardingDbWriter(String name, Function<String, ShardingDbWriterOperator> operatorConvert) {
        this.name = name;
        this.writerCreater = shardingObj -> operatorConvert.apply(String.format(getName(name), shardingObj.toString()));
    }

    private String getName(String name) {
        return name + "-%s";
    }

    public void removeOperatorAndFlush(Object shardingObject, boolean block) {
        ShardingDbWriterOperator operator = this.shardingObjectDbasynWriterMap.remove(shardingObject);
        if (operator != null) {
            operator.flush(block);
        }
    }

    public ShardingDbWriterOperator getShardingDbWriterOperator(Object shardingObject) {
        return shardingObjectDbasynWriterMap.get(shardingObject);
    }

    public void addParams(Object shardingObject, Object[] params) {
        if (params == null) {
            return;
        }
        ShardingDbWriterOperator shardingDbWriter = shardingObjectDbasynWriterMap.computeIfAbsent(shardingObject, writerCreater);
        shardingDbWriter.addParams(shardingObject, params);
    }

    public void addParamsList(Object shardingObject, List<Object[]> paramsList) {
        if (paramsList == null || paramsList.isEmpty()) {
            return;
        }
        ShardingDbWriterOperator shardingDbWriter = shardingObjectDbasynWriterMap.computeIfAbsent(shardingObject, writerCreater);
        shardingDbWriter.addParamsList(shardingObject, paramsList);
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public long getPeriodMS() {
        return Long.MAX_VALUE;
    }

    @Override
    public void flush(boolean block) {
        ReentrantLock lock = this.lock;
        if (block) {
            lock.lock();
        } else {
            if (!lock.tryLock()) {
                return;
            }
        }
        try {
            ConcurrentHashMap<Object, ShardingDbWriterOperator> objectDbasynWriterMap = this.shardingObjectDbasynWriterMap;
            objectDbasynWriterMap.values().forEach(op -> op.flush(block));
            objectDbasynWriterMap.clear();
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<MultiplyShardingDbWriter> flush db writer error!", t);
        } finally {
            lock.unlock();
        }
    }
}