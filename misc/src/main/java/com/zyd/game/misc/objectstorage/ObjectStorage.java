package com.zyd.game.misc.objectstorage;

import java.util.List;
import java.util.Map;

/**
 * <b>对象存取端口</b>：按 {@code (业务主键 id, key)} 读写一个对象，可选过期时间。
 *
 * <h2>key 的语义</h2>
 * 一个 {@code id} 下可以有多个 {@code key}（例如「同一个玩家的多份离线数据」）。
 * 所以主键是 {@code (id, key)} 两列，{@code key} 由调用方定名 —— 它是<b>数据契约的一部分</b>，
 * 改名等于读不到老数据。
 *
 * <h2>过期语义</h2>
 * <ul>
 *   <li>不过期：写入时不带秒数；</li>
 *   <li>相对过期：{@code seconds} 秒后读不到；</li>
 *   <li>绝对过期：{@code timestamp}（epoch 毫秒）之后读不到；</li>
 *   <li><b>过期不删行</b>：读的时候按 {@code ExpireDatetime} 过滤，行留在表里。
 *       需要回收空间要另做清理任务 —— 这一点必须写在调用方的预期里，否则表会一直长。</li>
 * </ul>
 *
 * <h2>失败语义</h2>
 * 读写失败<b>抛异常</b>（不返回 null / false 了事）：
 * {@code null} 在这套 API 里表示「没有这个 key」，把「库挂了」和「没存过」混成同一个返回值，
 * 调用方会静默走错分支。
 *
 * <p><b>并发</b>：实现必须可跨线程共享。
 */
public interface ObjectStorage {

    /** 存储名（用于日志与排查：同一张表可能被多个逻辑存储共用）。 */
    String getName();

    /** 读一个对象；没有该 key（或已过期）时返回 {@code null}。 */
    Object getObject(long id, String key);

    /** 批量读；不存在的 key 不出现在返回的 Map 里。 */
    Map<String, Object> getObjectMap(long id, List<String> keyList);

    /** 写一个对象（覆盖），不带过期。 */
    void setObject(long id, String key, Object object);

    /** 批量写（覆盖），不带过期。 */
    void setObjects(long id, Map<String, Object> keyObjectMap);

    /**
     * <b>仅当不存在时</b>写入，并设置相对过期。
     *
     * @return {@code true} = 这次写进去了；{@code false} = 已经有了（值没变）
     */
    boolean setObjectIfNotExists(long id, String key, Object object, int seconds);

    /** 写一个对象并设置相对过期（秒）。 */
    void setObjectAndExpireInSecond(long id, String key, Object object, int seconds);

    /** 写一个对象并设置绝对过期（epoch 毫秒）。 */
    void setObjectAndExpireAtTimestamp(long id, String key, Object object, long timestamp);

    /** 只改过期时间（值不变）；行不存在时什么也不做。 */
    void setObjectExpireInSeconds(long id, String key, int seconds);

    /** 删一个对象；返回「是否确实删掉了行」。 */
    boolean deleteObject(long id, String key);

    /** 批量删；返回每个 key 是否删掉。 */
    boolean[] deleteObjects(long id, List<String> keyList);
}
