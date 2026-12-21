package com.zyd.game.risk;

import java.util.List;
import java.util.Optional;

/**
 * <b>实体信号读取端口</b>：决策面按已知实体键读回证据。
 *
 * <p>与 {@link RiskSignalWriter} 成对：写方覆盖、读方按实体列表读（不做 KEYS 扫描）。
 * 实现由 GM 的决策面提供（基于会话 {@code RedisNode} 的 {@code GET}）。
 */
public interface RiskSignalReader {

    /**
     * 读一个实体的信号。
     *
     * @param type 实体类型短码
     * @param id   实体 id
     * @return 键不存在或值损坏时为空
     */
    Optional<RiskEntitySignal> read(String type, String id);

    /** 批量读（同一个存储往返里有多个键时用；实现可以逐条读）。 */
    default List<RiskEntitySignal> readAll(List<String[]> typeAndIds) {
        java.util.ArrayList<RiskEntitySignal> out = new java.util.ArrayList<>();
        for (String[] pair : typeAndIds) {
            read(pair[0], pair[1]).ifPresent(out::add);
        }
        return out;
    }

    /** 不读（默认：没有共享存储时）。 */
    RiskSignalReader NONE = (type, id) -> Optional.empty();
}
