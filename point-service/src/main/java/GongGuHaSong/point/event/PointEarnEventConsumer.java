package GongGuHaSong.point.event;

import GongGuHaSong.point.service.PointService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 주문 적립은 공구가 성사돼야 확정된다.
 *
 * 결제 완료(PENDING)는 적립 예정으로만 쌓고 사용할 수 없게 둔다. 환불이나 공구 미달성으로 결제가 뒤집히면
 * 예정분만 지우면 되므로(CANCEL), 사용자가 이미 써버려 회수하지 못하는 경우가 생기지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PointEarnEventConsumer {

    private final PointService pointService;

    @KafkaListener(topics = "point-earn-events", groupId = "point-service-group")
    public void handle(PointEarnEvent event) {
        // 예외를 삼키지 않는다 — 올려야 컨테이너가 재시도하고, 멱등성 키가 중복 반영을 막는다
        switch (event.getAction()) {
            case "PENDING":
                pointService.addPendingEarn(event.getUserId(), event.getPaymentId(), event.getPoints());
                break;
            case "CONFIRM":
                pointService.confirmPendingEarn(event.getUserId(), event.getPaymentId(), event.getPoints());
                break;
            case "CANCEL":
                pointService.cancelPendingEarn(event.getUserId(), event.getPaymentId(), event.getPoints());
                break;
            default:
                log.warn("알 수 없는 적립 이벤트: {}", event);
        }
    }
}
