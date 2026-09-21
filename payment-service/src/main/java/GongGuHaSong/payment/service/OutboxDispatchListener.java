package GongGuHaSong.payment.service;

import GongGuHaSong.payment.domain.CompensationOutbox;
import GongGuHaSong.payment.event.OutboxEnqueuedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 커밋이 확정된 뒤에만 외부로 내보낸다.
 *
 * - 커밋 전에 발행하면: 롤백돼도 이벤트는 이미 나가 있다 (없는 결제에 적립)
 * - 커밋 후 발행만 하면: 발행 실패나 프로세스 종료 시 이벤트가 사라진다
 *
 * 그래서 발행할 내용을 Outbox 행으로 같은 트랜잭션에 적재하고(유실 방지), 커밋 뒤 여기서 즉시 발행한다(지연 방지).
 * 여기서 실패하거나 발행 전에 프로세스가 죽어도 행이 PENDING으로 남아 스케줄러가 다시 보낸다.
 * 롤백되면 이 리스너는 호출되지 않고 행도 함께 사라진다.
 */
@Component
@RequiredArgsConstructor
public class OutboxDispatchListener {

    private final CompensationService compensationService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void dispatchAfterCommit(OutboxEnqueuedEvent event) {
        for (CompensationOutbox row : event.getRows()) {
            compensationService.dispatch(row);
        }
    }
}
