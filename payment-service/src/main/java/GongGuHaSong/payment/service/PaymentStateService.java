package GongGuHaSong.payment.service;

import GongGuHaSong.payment.domain.CompensationOutbox;
import GongGuHaSong.payment.domain.Payment;
import GongGuHaSong.payment.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

import static GongGuHaSong.payment.service.CompensationService.newRow;
import static GongGuHaSong.payment.service.CompensationService.paymentScopedKey;

/**
 * 결제 상태 전이와, 그 전이에 딸린 외부 작업(Outbox 행)을 한 트랜잭션으로 커밋한다.
 *
 * COMPLETED ──(공구 성사)──→ SETTLED   : 적립 예정분 확정
 *     └──────(환불·미달성)──→ REFUNDED : 포인트·카드·재고 복구, 적립 예정분 삭제
 *
 * PaymentService에서 분리한 이유: 같은 클래스 안에서 부르면 프록시를 거치지 않아 @Transactional이 열리지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentStateService {

    public static final String COMPLETED = "COMPLETED";
    public static final String SETTLED = "SETTLED";
    public static final String REFUNDED = "REFUNDED";

    private final PaymentRepository paymentRepository;
    private final CardService cardService;
    private final CompensationService compensationService;

    public static int earnPointsOf(int quantity) {
        return quantity * 100;
    }

    /** 결제 기록 저장 + 적립 예정 요청을 같은 트랜잭션에. 저장이 롤백되면 적립 요청도 없다. */
    @Transactional
    public Payment recordCompleted(Payment payment) {
        Payment saved = paymentRepository.save(payment);
        compensationService.enqueue(List.of(earnRow("POINT_EARN_PENDING", saved)));
        return saved;
    }

    /** 공구 성사 — COMPLETED인 결제만 SETTLED로 옮기고 적립을 확정한다. 이미 환불됐으면 false. */
    @Transactional
    public boolean settle(Payment payment) {
        if (paymentRepository.transitionStatus(payment.getId(), COMPLETED, SETTLED) == 0) {
            return false;
        }
        compensationService.enqueue(List.of(earnRow("POINT_EARN_CONFIRM", payment)));
        return true;
    }

    /**
     * 환불 — COMPLETED인 결제만 REFUNDED로 옮긴다. 이미 성사(SETTLED)됐거나 환불됐으면 false.
     * 상태를 먼저 선점하므로 배치의 성사 처리와 동시에 들어와도 둘 중 하나만 실행된다.
     * 카드 환불은 같은 DB라 이 트랜잭션에서 바로 하고, 다른 서비스로 가는 복구는 Outbox로 넘긴다.
     */
    @Transactional
    public boolean refund(Payment payment, String reason) {
        if (paymentRepository.transitionStatus(payment.getId(), COMPLETED, REFUNDED) == 0) {
            return false;
        }

        if (payment.getCardAmount() > 0 && payment.getCardId() != null) {
            cardService.refundCardPayment(payment.getCardId(), payment.getCardAmount());
        }

        List<CompensationOutbox> rows = new ArrayList<>();
        if (payment.getPointUsed() > 0) {
            rows.add(newRow(payment.getOrderId(), payment.getUserId(), "POINT_RESTORE", payment.getPointUsed(),
                null, paymentScopedKey(payment.getId(), "REFUND_POINT_RESTORE")));
        }
        if (payment.getProductId() != null) {
            rows.add(newRow(payment.getOrderId(), payment.getUserId(), "STOCK_RESTORE", payment.getQuantity(),
                payment.getProductId(), paymentScopedKey(payment.getId(), "REFUND_STOCK_RESTORE")));
        }
        rows.add(earnRow("POINT_EARN_CANCEL", payment));
        compensationService.enqueue(rows);

        log.info("[REFUND] 결제 {} 환불 ({}): point={}P, card={}원", payment.getId(), reason,
            payment.getPointUsed(), payment.getCardAmount());
        return true;
    }

    private CompensationOutbox earnRow(String type, Payment payment) {
        return newRow(payment.getOrderId(), payment.getUserId(), type, earnPointsOf(payment.getQuantity()),
            String.valueOf(payment.getId()), paymentScopedKey(payment.getId(), type));
    }
}
