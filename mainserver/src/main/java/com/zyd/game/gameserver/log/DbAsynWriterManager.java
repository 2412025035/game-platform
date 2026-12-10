package com.zyd.game.gameserver.log;

import com.zyd.game.gameserver.config.ConfigInitial;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SimpleScheduleManagement;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class DbAsynWriterManager implements ConfigInitial {

	public static final DbAsynWriterManager instance = new DbAsynWriterManager();

	private static final long awaitTerminationMS = 60000L;// 1分钟，等待关闭时间稍长些

	private final ConcurrentHashMap<String, DbAsynWriter> writerMap = new ConcurrentHashMap<>();
	private final SimpleScheduleManagement scheduler = SimpleScheduleManagement.create(MainLogger.defaultLog, 10, awaitTerminationMS, "<<MSDbAsynWriterScheduler>>");

	private DbAsynWriterManager() {
	}

	@Override
	public void initial() {
		this.scheduler.start();
	}

	@Override
	public void destory() {
		this.scheduler.shutdown();
		for (DbAsynWriter writer : writerMap.values()) {
			writer.flush(true);
		}
	}

	@SuppressWarnings("unchecked")
	public <T extends DbAsynWriter> T getDbAsynWriter(String name) {
		return (T) writerMap.get(name);
	}

	@SuppressWarnings("unchecked")
	public <T extends DbAsynWriter> T addDbAsynWriter(T writer) {
		String name = writer.getName();
		DbAsynWriter oldWriter = writerMap.putIfAbsent(name, writer);
		if (oldWriter != null) {
			return (T) oldWriter;
		}
		this.scheduler.register(new JobContext(new Runnable() {
			@Override
			public void run() {
				writer.flush(false);
			}
		}, ScheduleType.WithFixedDelay, writer.getPeriodMS(), writer.getPeriodMS(), TimeUnit.MILLISECONDS));
		return writer;
	}

	public void executeFlush(DbAsynWriter writer) {
		this.scheduler.register(new JobContext(new Runnable() {
			@Override
			public void run() {
				writer.flush(false);
			}
		}, ScheduleType.Once, 0, 0, TimeUnit.MILLISECONDS));
	}

}
