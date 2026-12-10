package com.zyd.game.gameserver.log;

import java.util.List;

public interface ShardingDbWriterOperator {
    void addParams(Object shardingObject, Object[] params);

    void addParamsList(Object shardingObject, List<Object[]> paramsList);

    void flush(boolean block);
}
