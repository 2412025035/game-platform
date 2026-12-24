package com.zyd.game.gm.actorpermit;

import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.observation.permit.JdbcPermitExpansionEventQueryStore;
import com.zyd.game.misc.observation.permit.PermitExpansionEventQueryStore;

/**
 * 扩容记录只读查询的装配。
 *
 * <p><b>复用审计库的连接池</b>（{@code gmAuditDataSource}）：两者都在 {@code platform_gm}，
 * 为一张只读表再开池没有收益（多一份凭据、多一份要关的资源）。
 * 条件也随审计走：{@code gm.audit.enabled=false} 时没有运营库，本 bean 与接口都不存在。
 *
 * <p><b>为什么 bean 方法返回接口类型</b>：控制器只需要读能力；
 * 若返回具体 JDBC 实现，将来换实现要改控制器，而这里本来就只有「查一页」一件事。
 */
@Configuration
@ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
public class GmActorPermitConfig {

    /**
     * 扩容记录查询端口。
     *
     * @param gmAuditDataSource 运营库连接池（由 {@code GmAuditConfig} 创建）
     * @return 只读查询实现
     */
    @Bean
    public PermitExpansionEventQueryStore actorPermitExpansionQueryStore(
            @Qualifier("gmAuditDataSource") HikariDataSource gmAuditDataSource) {
        return new JdbcPermitExpansionEventQueryStore(new Jdbc(gmAuditDataSource));
    }

    /**
     * 分页响应体。<b>为什么不直接返回 {@code List}</b>：前端要知道「还有没有下一页」才敢做
     * "加载更多"；让前端靠「本页是否满 50 行」猜，会在最后恰好 50 行时多请求一次空页。
     *
     * @param rows    本页行
     * @param limit   实际生效的每页大小（不是请求里传的那个）
     * @param offset  实际生效的偏移
     * @param hasMore 是否还有下一页
     */
    public record ExpansionPage(List<Row> rows, int limit, int offset, boolean hasMore) {
    }

    /**
     * 一行扩容记录的视图。
     *
     * <p><b>为什么单独一个视图类型，不直接把 misc 的 {@code PermitExpansionEvent} 返回给前端</b>：
     * 那个类型带 {@code summary()} 等内部措辞，且它的字段顺序与列顺序绑定；
     * 一旦有人为了「页面上多一列」去改它，写侧（游戏服）的 SQL 也会跟着动。
     * 视图与写出两套字段是刻意的隔离。
     *
     * @param occurredAtMs   扩容生效时刻
     * @param nodeId         发生扩容的节点
     * @param module         模块名
     * @param profile        档位
     * @param fromPermit     扩容前额度
     * @param toPermit       扩容后额度
     * @param deniedInWindow 触发扩容的本周期被挡回次数
     * @param maxPermits     模块声明的上限
     */
    public record Row(long occurredAtMs, String nodeId, String module, String profile,
                      int fromPermit, int toPermit, long deniedInWindow, int maxPermits) {
    }
}
