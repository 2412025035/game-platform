package com.zyd.game.loginserver.risk;

/**
 * <b>客户端上报的受理入口（服务端侧）</b>：{@code clientTs} 可信度校验 + {@code reportId} 去重。
 *
 * <h2>为什么两者放在一起</h2>
 * 服务端对上报告只有两个判断：「这条数据有没有分析价值」（时间戳）与「是不是重复」
 * （幂等）。两者都失败即丢弃并计数，绝不参与任何安全决策（限频、判定间隔一律用服务端时钟）。
 *
 * <h2>为什么 payloadHash 不在这里</h2>
 * 载荷指纹的校验需要原始字节，属于具体传输层的职责；这里只处理已经解析出的元数据，
 * 保持与协议无关。
 *
 * <p><b>并发</b>：无状态（计数在协作者里）。
 */
public final class ClientReportIntake {

    private final com.zyd.game.risk.ClientReportValidator validator;

    private final ClientReportDeduper deduper;

    public ClientReportIntake(com.zyd.game.risk.ClientReportValidator validator,
                              ClientReportDeduper deduper) {
        if (validator == null || deduper == null) {
            throw new IllegalArgumentException("validator / deduper 不能为空");
        }
        this.validator = validator;
        this.deduper = deduper;
    }

    /**
     * 受理一条上报。
     *
     * @param reportId      客户端生成的稳定 id
     * @param clientTsMs    客户端时间戳
     * @param serverTsMs    服务端当前时间
     * @return 接受时为 {@code true}（可入库 / 聚合）；时间戳不可信或重复时为 {@code false}
     */
    public boolean accept(String reportId, long clientTsMs, long serverTsMs) {
        if (!validator.timestampAcceptable(clientTsMs, serverTsMs)) {
            return false;
        }
        return deduper.accept(reportId);
    }

    /** 去重器（指标 / 用例）。 */
    public ClientReportDeduper deduper() {
        return deduper;
    }
}
