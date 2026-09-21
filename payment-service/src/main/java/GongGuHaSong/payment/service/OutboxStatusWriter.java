package GongGuHaSong.payment.service;

import GongGuHaSong.payment.repository.CompensationOutboxRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;

/**
 * Outbox 행 상태 기록 — 항상 새 트랜잭션.
 *
 * AFTER_COMMIT 리스너 안에서는 원래 트랜잭션이 이미 커밋됐지만 자원은 아직 묶여 있어서,
 * 그냥 저장하면 끝난 트랜잭션에 참여하고 커밋이 다시 일어나지 않는다(변경이 조용히 사라진다).
 * 그래서 리스너와 스케줄러가 쓰는 상태 기록은 REQUIRES_NEW로 따로 커밋한다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxStatusWriter {

    private final CompensationOutboxRepository outboxRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markCompleted(Long outboxId) {
        outboxRepository.findById(outboxId).ifPresent(outbox -> {
            outbox.setStatus("COMPLETED");
            outbox.setCompletedAt(new Date());
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(Long outboxId, String errorMessage, int maxRetry) {
        outboxRepository.findById(outboxId).ifPresent(outbox -> {
            if (!"PENDING".equals(outbox.getStatus())) {
                return;   // 다른 경로(즉시 발행 / 스케줄러)가 이미 끝냈다
            }
            outbox.setRetryCount(outbox.getRetryCount() + 1);
            outbox.setErrorMessage(errorMessage);
            if (outbox.getRetryCount() >= maxRetry) {
                outbox.setStatus("FAILED");
                log.error("[OUTBOX] 최종 실패 ({}회 재시도): type={}, userId={}",
                    maxRetry, outbox.getType(), outbox.getUserId());
            }
        });
    }
}
