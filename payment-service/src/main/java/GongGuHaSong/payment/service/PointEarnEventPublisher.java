package GongGuHaSong.payment.service;

import GongGuHaSong.payment.event.PointEarnEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class PointEarnEventPublisher {

    public static final String TOPIC = "point-earn-events";
    private static final long SEND_TIMEOUT_SECONDS = 5;

    private final KafkaTemplate<String, PointEarnEvent> kafkaTemplate;

    /**
     * 브로커가 받았다는 응답까지 기다린다. 실패는 예외로 올려 Outbox 행이 PENDING으로 남게 한다.
     * 파티션 키는 userId — 같은 사용자의 PENDING → CONFIRM/CANCEL이 한 파티션에서 순서대로 소비된다.
     */
    public void publish(PointEarnEvent event) {
        try {
            kafkaTemplate.send(TOPIC, event.getUserId(), event).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            log.info("적립 이벤트 발행: action={}, paymentId={}, points={}",
                event.getAction(), event.getPaymentId(), event.getPoints());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("적립 이벤트 발행 중단: paymentId=" + event.getPaymentId(), e);
        } catch (Exception e) {
            throw new IllegalStateException("적립 이벤트 발행 실패: paymentId=" + event.getPaymentId(), e);
        }
    }
}
