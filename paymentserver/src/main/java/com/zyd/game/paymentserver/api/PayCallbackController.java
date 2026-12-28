package com.zyd.game.paymentserver.api;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.zyd.game.paymentserver.PayProperties;
import com.zyd.game.paymentserver.audit.PayCallbackLog;
import com.zyd.game.paymentserver.audit.PayCallbackLogStore;
import com.zyd.game.paymentserver.channel.CallbackDigests;
import com.zyd.game.paymentserver.channel.CallbackNotification;
import com.zyd.game.paymentserver.channel.PayChannelVerifier;
import com.zyd.game.paymentserver.channel.RequestHeaders;
import com.zyd.game.paymentserver.deliver.DeliveryWorker;
import com.zyd.game.paymentserver.order.CallbackSettlement;
import com.zyd.game.paymentserver.order.PayOrder;
import com.zyd.game.paymentserver.order.PayOrderStore;

/**
 * 渠道回调入口：{@code POST /pay/callback/{channel}}。
 *
 * <p><b>处理顺序</b>（见 {@code archive/plans/done/payment-callback-plan.md} §6）：
 * <ol>
 *   <li>找到渠道的验签实现（未配置 → 404，fail-closed）；</li>
 *   <li>验签 + 解析（失败 → 渠道约定的失败应答，只写审计）；</li>
 *   <li>结案：落账 / 判重 / 金额不符（{@link CallbackSettlement}）；</li>
 *   <li>回渠道成功（只表示「订单已持久化」，不表示已发货）；</li>
 *   <li>唤醒发货（失败也无妨，对账轮询兜底）。</li>
 * </ol>
 *
 * <p><b>为什么原始字节进、不进 JSON</b>：签名按原文计算；先反序列化再拼回去必然改变字节
 * （顺序、空白、编码），验签就会时好时坏。
 *
 * <p><b>为什么 200 不代表发货成功</b>：渠道只关心「我推的这单你收下了没有」。
 * 回失败会让渠道无限重推，而重推并不能让游戏服变得可用。
 */
@RestController
public class PayCallbackController {

    /** 渠道约定的成功应答（真实渠道各有不同，接渠道时按协议改）。 */
    static final String SUCCESS_BODY = "SUCCESS";

    /** 渠道约定的失败应答。 */
    static final String FAILURE_BODY = "FAIL";

    private final Map<String, PayChannelVerifier> verifiers;
    private final CallbackSettlement settlement;
    private final PayCallbackLogStore audit;
    private final DeliveryWorker delivery;
    private final PayOrderStore orders;

    public PayCallbackController(Map<String, PayChannelVerifier> verifiers, CallbackSettlement settlement,
                                 PayCallbackLogStore audit, DeliveryWorker delivery, PayOrderStore orders) {
        this.verifiers = Map.copyOf(verifiers);
        this.settlement = settlement;
        this.audit = audit;
        this.delivery = delivery;
        this.orders = orders;
    }

    /**
     * 收回调。
     *
     * @param channel 渠道标识（URL 段）
     * @param rawBody 原始请求字节
     * @param request 只用于取头部与来源地址
     * @return 渠道约定的成功/失败串
     */
    @PostMapping("/pay/callback/{channel}")
    public ResponseEntity<String> callback(@PathVariable("channel") String channel,
                                           @RequestBody(required = false) byte[] rawBody,
                                           HttpServletRequest request) throws IOException {
        long nowMs = System.currentTimeMillis();
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        String clientIp = ClientAddress.of(request, false);
        String digest = CallbackDigests.sha256Hex(body);
        PayChannelVerifier verifier = verifiers.get(channel);
        if (verifier == null) {
            audit.append(new PayCallbackLog(channel, null, null, false, PayCallbackLog.Outcome.REJECTED,
                    digest, clientIp, nowMs));
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(FAILURE_BODY);
        }
        PayChannelVerifier.Parsed parsed = verifier.parse(body, new RequestHeaders(headersOf(request)), nowMs);
        if (!parsed.isOk()) {
            boolean signOk = !"BAD_SIGN".equals(parsed.outcome());
            PayCallbackLog.Outcome outcome = switch (parsed.outcome()) {
                case "BAD_SIGN" -> PayCallbackLog.Outcome.BAD_SIGN;
                case "BAD_PAYLOAD" -> PayCallbackLog.Outcome.BAD_PAYLOAD;
                case "STALE_TIMESTAMP" -> PayCallbackLog.Outcome.STALE_TIMESTAMP;
                default -> PayCallbackLog.Outcome.REJECTED;
            };
            audit.append(new PayCallbackLog(channel, null, null, signOk, outcome, digest, clientIp, nowMs));
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(FAILURE_BODY);
        }
        CallbackNotification notification = parsed.notification();
        // 订单内容由订单号 + 商品定义冻结；渠道只提供订单号与金额，不能决定发什么。
        java.util.Optional<PayOrderStore.Loaded> existing = orders.find(notification.orderId());
        PayOrder order;
        if (existing.isPresent()) {
            order = existing.get().toPayOrder();
        } else {
            audit.append(new PayCallbackLog(channel, notification.orderId(), notification.thirdOrderId(), true,
                    PayCallbackLog.Outcome.REJECTED, digest, clientIp, nowMs));
            // 未知订单：没有商品定义就不知道该发什么，拒绝而不是猜。
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(FAILURE_BODY);
        }
        CallbackSettlement.Result result = settlement.settle(notification, order,
                notification.paidTimeMs() > 0 ? notification.paidTimeMs() : null, nowMs);
        PayCallbackLog.Outcome outcome = switch (result) {
            case ACCEPTED -> PayCallbackLog.Outcome.ACCEPTED;
            case DUPLICATE -> PayCallbackLog.Outcome.DUPLICATE;
            case CONFLICT -> PayCallbackLog.Outcome.CONFLICT;
            case BAD_AMOUNT -> PayCallbackLog.Outcome.BAD_AMOUNT;
            case NOT_PAID -> PayCallbackLog.Outcome.NOT_PAID;
        };
        audit.append(new PayCallbackLog(channel, notification.orderId(), notification.thirdOrderId(), true,
                outcome, digest, clientIp, nowMs));
        if (result == CallbackSettlement.Result.CONFLICT || result == CallbackSettlement.Result.BAD_AMOUNT) {
            // 篡改或渠道侧异常：不回成功，让渠道保留重推并触发人工核对。
            return ResponseEntity.status(HttpStatus.CONFLICT).body(FAILURE_BODY);
        }
        orders.markChannelAcked(order.orderId(), nowMs);
        if (result == CallbackSettlement.Result.ACCEPTED) {
            try {
                // 同步推进一小步：正常情况下渠道回包前就发货完成；失败由对账兜底。
                delivery.runOnce(nowMs);
            } catch (RuntimeException ignored) {
                // 回渠道不受发货影响：订单已持久化，对账会继续推进。
            }
        }
        return ResponseEntity.ok(SUCCESS_BODY);
    }

    private static Map<String, String> headersOf(HttpServletRequest request) {
        Map<String, String> headers = new java.util.HashMap<>();
        java.util.Enumeration<String> names = request.getHeaderNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String name = names.nextElement();
                headers.put(name, request.getHeader(name));
            }
        }
        return headers;
    }
}
