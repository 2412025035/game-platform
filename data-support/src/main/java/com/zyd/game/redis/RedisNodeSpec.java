package com.zyd.game.redis;

/**
 * 一个 Redis 节点的<b>建池参数</b>（值对象）：从资源库读出来，交给 {@link RedisManager} 建连接池。
 *
 * <p><b>为什么单独一个类型</b>：配置加载器（消费方实现）只负责「读配置 + 校验」，
 * {@link RedisManager} 只负责「建池 + 生命周期」。中间用这个不可变对象隔开，
 * 于是配置解析可以单独测（不需要真 Redis），也不会把 {@code JedisPool} 漏到加载器里。
 *
 * <p><b>只有一个地址</b>：现有部署（基线 {@code resource_data.sql} 与本机覆盖脚本
 * {@code db/schema/92-resource.local-overlay.sql}）每个节点都只有<b>一个</b> {@code host:port}，
 * {@code IsStartReadFromSlave} 也都是 {@code false}。所以这里只存一个地址；
 * 加载器遇到多地址会<b>启动期失败</b>（见 mainserver 的 {@code RedisConfigLoader}）。
 */
public final class RedisNodeSpec {

    private final String name;
    private final String host;
    private final int port;
    /**
     * Redis 逻辑库编号（默认 0）；多环境复用同一实例时按环境配置不同 DB，防止会话串读。
     */
    private final int database;
    private final int maxTotal;
    private final int maxIdle;
    private final long maxWaitMillis;
    private final boolean testOnBorrow;
    private final int connectionTimeoutMs;
    private final int soTimeoutMs;

    public RedisNodeSpec(String name, String host, int port, int database, int maxTotal, int maxIdle,
                         long maxWaitMillis, boolean testOnBorrow, int connectionTimeoutMs,
                         int soTimeoutMs) {
        if (database < 0) {
            throw new IllegalArgumentException("Redis 逻辑库编号不能为负：" + database);
        }
        this.name = name;
        this.host = host;
        this.port = port;
        this.database = database;
        this.maxTotal = maxTotal;
        this.maxIdle = maxIdle;
        this.maxWaitMillis = maxWaitMillis;
        this.testOnBorrow = testOnBorrow;
        this.connectionTimeoutMs = connectionTimeoutMs;
        this.soTimeoutMs = soTimeoutMs;
    }

    /**
     * 节点别名，形如 {@code session_redis1}（前缀即「用途」）。
     */
    public String name() {
        return name;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public int database() {
        return database;
    }

    public int maxTotal() {
        return maxTotal;
    }

    public int maxIdle() {
        return maxIdle;
    }

    public long maxWaitMillis() {
        return maxWaitMillis;
    }

    public boolean testOnBorrow() {
        return testOnBorrow;
    }

    public int connectionTimeoutMs() {
        return connectionTimeoutMs;
    }

    public int soTimeoutMs() {
        return soTimeoutMs;
    }

    /**
     * 诊断用：{@code node=xxx host:port}，<b>不含口令</b>（Redis 配置里本来也没有口令字段）。
     */
    @Override
    public String toString() {
        return "RedisNodeSpec[" + name + " " + host + ":" + port + "/" + database
                + " maxTotal=" + maxTotal + " maxIdle=" + maxIdle + " maxWaitMillis=" + maxWaitMillis
                + " testOnBorrow=" + testOnBorrow + " connectionTimeout=" + connectionTimeoutMs
                + " soTimeout=" + soTimeoutMs + ']';
    }
}
