package GongGuHaSong.payment.event;

import GongGuHaSong.payment.domain.CompensationOutbox;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/** 트랜잭션 안에서 Outbox 행이 적재됐다는 애플리케이션 내부 이벤트. 커밋 뒤 즉시 발행에 쓴다. */
@Getter
@RequiredArgsConstructor
public class OutboxEnqueuedEvent {
    private final List<CompensationOutbox> rows;
}
