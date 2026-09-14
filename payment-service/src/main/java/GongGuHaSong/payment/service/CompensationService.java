package GongGuHaSong.payment.service;

import GongGuHaSong.payment.domain.CompensationOutbox;
import GongGuHaSong.payment.event.OutboxEnqueuedEvent;
import GongGuHaSong.payment.event.PointEarnEvent;
import GongGuHaSong.payment.repository.CompensationOutboxRepository;
import GongGuHaSong.payment.client.PointRestClient;
import GongGuHaSong.payment.client.ProductRestClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class CompensationService {

    private final CompensationOutboxRepository outboxRepository;
    private final PointRestClient pointRestClient;
    private final ProductRestClient productRestClient;
    private final CardService cardService;
    private final PointEarnEventPublisher pointEarnEventPublisher;
    private final OutboxStatusWriter outboxStatusWriter;
    private final ApplicationEventPublisher applicationEventPublisher;

    private static final int MAX_RETRY = 5;

    /**
     * 보상 멱등성 키 — 주문 단위.
     *
     * 재고 차감처럼 **주문 하나당 한 번만 생기는** 보상에 쓴다.
     * 같은 주문을 몇 번 재시도하든 order-service가 차감한 재고는 1회분이므로, 복구도 주문당 한 번이어야 한다.
     */
    public static String orderScopedKey(String orderId, String type) {
        return orderId + ":" + type;
    }

    /**
     * 보상 멱등성 키 — 결제 시도 단위.
     *
     * 포인트 차감처럼 **결제를 재시도할 때마다 새로 생기는** 보상에 쓴다.
     * 주문 단위로 잡으면 1차 시도의 복구가 키를 선점해서, 2차 시도에서 차감된 포인트가
     * "이미 복구했다"며 건너뛰어져 그대로 유실된다.
     *
     * 어느 쪽이든 즉시 보상과 Outbox 재시도는 같은 키를 공유한다. 그래서 "상대 서비스에서는
     * 커밋됐는데 응답만 유실된" 경우에도 재시도가 잔액/재고를 두 번 건드리지 않는다.
     */
    public static String attemptScopedKey(String orderId, String attemptId, String type) {
        return orderId + ":" + attemptId + ":" + type;
    }

    /**
     * 결제 단위 키 — 완료된 결제 한 건에 딸린 대상(적립, 환불 복구)에 쓴다.
     * 환불된 주문을 같은 orderId로 다시 결제하면 결제 행이 새로 생기므로, 주문 단위로 잡으면 두 번째 결제의 적립·환불이 막힌다.
     */
    public static String paymentScopedKey(Long paymentId, String type) {
        return "payment-" + paymentId + ":" + type;
    }

    /**
     * 보상 실패 건을 outbox에 저장한다.
     * SAGA catch 블록에서 보상 호출이 실패했을 때 호출된다.
     */
    public void saveFailedCompensation(String orderId, String userId, String type,
                                        int amount, String targetId, String compensationKey,
                                        String errorMessage) {
        CompensationOutbox outbox = newRow(orderId, userId, type, amount, targetId, compensationKey);
        outbox.setErrorMessage(errorMessage);
        outboxRepository.save(outbox);
        log.info("[OUTBOX] 보상 실패 건 저장: type={}, userId={}, amount={}", type, userId, amount);
    }

    public static CompensationOutbox newRow(String orderId, String userId, String type,
                                            int amount, String targetId, String key) {
        CompensationOutbox outbox = new CompensationOutbox();
        outbox.setOrderId(orderId);
        outbox.setUserId(userId);
        outbox.setType(type);
        outbox.setAmount(amount);
        outbox.setTargetId(targetId);
        outbox.setCompensationKey(key);
        outbox.setStatus("PENDING");
        outbox.setRetryCount(0);
        outbox.setCreatedAt(new Date());
        return outbox;
    }

    /**
     * 호출한 트랜잭션 안에서 Outbox 행을 적재한다. 상태 전이와 같은 트랜잭션이어야 해서 MANDATORY.
     * 커밋되면 OutboxDispatchListener가 즉시 발행하고, 롤백되면 행도 발행도 없다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(List<CompensationOutbox> rows) {
        if (rows.isEmpty()) {
            return;
        }
        outboxRepository.saveAll(rows);
        applicationEventPublisher.publishEvent(new OutboxEnqueuedEvent(rows));
    }

    /**
     * 30초마다 PENDING 상태의 행을 재시도한다. 최대 5회까지 재시도하고, 5회 초과 시 FAILED로 전환한다.
     * 커밋 직후 즉시 발행이 실패했거나, 발행 전에 프로세스가 죽은 행도 여기서 다시 나간다.
     */
    @Scheduled(fixedRate = 30000)
    public void retryFailedCompensations() {
        List<CompensationOutbox> pendings = outboxRepository
            .findByStatusAndRetryCountLessThan("PENDING", MAX_RETRY);
        for (CompensationOutbox outbox : pendings) {
            dispatch(outbox);
        }
    }

    /**
     * 행 하나를 실행한다. 원격 호출은 트랜잭션 밖에서 하고(대기 중 커넥션 점유 방지), 상태만 새 트랜잭션으로 기록한다.
     * 즉시 발행과 스케줄러가 같은 행을 겹쳐 실행할 수 있지만, 모든 원격 대상이 멱등성 키로 중복을 거른다.
     */
    public void dispatch(CompensationOutbox outbox) {
        // 즉시 보상이 쓴 키를 그대로 재사용한다 (키를 여기서 다시 만들면 시도 단위 키가 깨진다)
        String key = outbox.getCompensationKey();
        try {
            switch (outbox.getType()) {
                case "POINT_RESTORE":
                    pointRestClient.cancelPoints(
                        outbox.getUserId(), outbox.getAmount(),
                        "포인트 복구 (orderId=" + outbox.getOrderId() + ")", key);
                    break;
                case "CARD_REFUND":
                    // 같은 프로세스 안의 DB 연산이라 "성공했는데 응답만 유실" 되는 구간이 없다 → 키 불필요
                    cardService.refundCardPayment(outbox.getTargetId(), outbox.getAmount());
                    break;
                case "STOCK_RESTORE":
                    productRestClient.restoreStock(outbox.getTargetId(), outbox.getAmount(), key);
                    break;
                case "POINT_EARN_REVOKE":
                    // 이전 버전(주문 확정 시 적립)에서 적재된 행 처리용
                    pointRestClient.usePoints(
                        outbox.getUserId(), outbox.getAmount(),
                        "적립 회수 (orderId=" + outbox.getOrderId() + ")", key);
                    break;
                case "POINT_EARN_PENDING":
                case "POINT_EARN_CONFIRM":
                case "POINT_EARN_CANCEL":
                    pointEarnEventPublisher.publish(new PointEarnEvent(
                        outbox.getType().substring("POINT_EARN_".length()),
                        Long.valueOf(outbox.getTargetId()), outbox.getOrderId(),
                        outbox.getUserId(), outbox.getAmount()));
                    break;
                default:
                    throw new IllegalStateException("알 수 없는 Outbox 타입: " + outbox.getType());
            }
            outboxStatusWriter.markCompleted(outbox.getId());
            log.info("[OUTBOX] 실행 성공: type={}, userId={}, retryCount={}",
                outbox.getType(), outbox.getUserId(), outbox.getRetryCount());
        } catch (Exception e) {
            log.warn("[OUTBOX] 실행 실패 → PENDING 유지: type={}, error={}", outbox.getType(), e.getMessage());
            outboxStatusWriter.recordFailure(outbox.getId(), e.getMessage(), MAX_RETRY);
        }
    }
}
