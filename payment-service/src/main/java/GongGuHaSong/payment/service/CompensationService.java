package GongGuHaSong.payment.service;

import GongGuHaSong.payment.domain.CompensationOutbox;
import GongGuHaSong.payment.repository.CompensationOutboxRepository;
import GongGuHaSong.payment.client.PointRestClient;
import GongGuHaSong.payment.client.ProductRestClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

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

    private static final int MAX_RETRY = 5;

    /**
     * 보상 멱등성 키 — 주문 단위.
     *
     * 재고 차감, 주문 적립처럼 **주문 하나당 한 번만 생기는** 보상에 쓴다.
     * 같은 주문을 몇 번 재시도하든 order-service가 차감한 재고와 주문 확정 때 들어온 적립은
     * 1회분이므로, 복구와 회수도 주문당 한 번이어야 한다.
     * 적립 회수를 시도 단위로 잡으면 재시도마다 적립분이 다시 회수된다.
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
     * 보상 실패 건을 outbox에 저장한다.
     * SAGA catch 블록에서 보상 호출이 실패했을 때 호출된다.
     */
    public void saveFailedCompensation(String orderId, String userId, String type,
                                        int amount, String targetId, String compensationKey,
                                        String errorMessage) {
        CompensationOutbox outbox = new CompensationOutbox();
        outbox.setOrderId(orderId);
        outbox.setUserId(userId);
        outbox.setType(type);
        outbox.setAmount(amount);
        outbox.setTargetId(targetId);
        outbox.setCompensationKey(compensationKey);
        outbox.setStatus("PENDING");
        outbox.setRetryCount(0);
        outbox.setErrorMessage(errorMessage);
        outbox.setCreatedAt(new Date());
        outboxRepository.save(outbox);
        log.info("[OUTBOX] 보상 실패 건 저장: type={}, userId={}, amount={}", type, userId, amount);
    }

    /**
     * 30초마다 PENDING 상태의 보상 건을 재시도한다.
     * 최대 5회까지 재시도하고, 5회 초과 시 FAILED로 전환한다.
     */
    @Scheduled(fixedRate = 30000)
    public void retryFailedCompensations() {
        List<CompensationOutbox> pendings = outboxRepository
            .findByStatusAndRetryCountLessThan("PENDING", MAX_RETRY);

        for (CompensationOutbox outbox : pendings) {
            // 즉시 보상이 쓴 키를 그대로 재사용한다 (키를 여기서 다시 만들면 시도 단위 키가 깨진다)
            String key = outbox.getCompensationKey();
            try {
                switch (outbox.getType()) {
                    case "POINT_RESTORE":
                        pointRestClient.cancelPoints(
                            outbox.getUserId(), outbox.getAmount(),
                            "OUTBOX 재시도 포인트 복구 (orderId=" + outbox.getOrderId() + ")", key);
                        break;
                    case "CARD_REFUND":
                        // 같은 프로세스 안의 DB 연산이라 "성공했는데 응답만 유실" 되는 구간이 없다 → 키 불필요
                        cardService.refundCardPayment(outbox.getTargetId(), outbox.getAmount());
                        break;
                    case "STOCK_RESTORE":
                        productRestClient.restoreStock(outbox.getTargetId(), outbox.getAmount(), key);
                        break;
                    case "POINT_EARN_REVOKE":
                        pointRestClient.usePoints(
                            outbox.getUserId(), outbox.getAmount(),
                            "OUTBOX 재시도 적립 회수 (orderId=" + outbox.getOrderId() + ")", key);
                        break;
                }

                outbox.setStatus("COMPLETED");
                outbox.setCompletedAt(new Date());
                outboxRepository.save(outbox);
                log.info("[OUTBOX] 보상 재시도 성공: type={}, userId={}, retryCount={}",
                    outbox.getType(), outbox.getUserId(), outbox.getRetryCount());

            } catch (Exception e) {
                outbox.setRetryCount(outbox.getRetryCount() + 1);
                outbox.setErrorMessage(e.getMessage());
                if (outbox.getRetryCount() >= MAX_RETRY) {
                    outbox.setStatus("FAILED");
                    log.error("[OUTBOX] 보상 최종 실패 ({}회 재시도): type={}, userId={}",
                        MAX_RETRY, outbox.getType(), outbox.getUserId());
                }
                outboxRepository.save(outbox);
            }
        }
    }
}
