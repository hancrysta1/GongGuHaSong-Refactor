package GongGuHaSong.payment.service;

import GongGuHaSong.payment.domain.Payment;
import GongGuHaSong.payment.repository.PaymentRepository;
import GongGuHaSong.payment.client.PointRestClient;
import GongGuHaSong.payment.client.ProductRestClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final PointRestClient pointRestClient;
    private final ProductRestClient productRestClient;
    private final CardService cardService;
    private final HmacService hmacService;
    private final CompensationService compensationService;

    /** 부하 테스트용 장애 주입 확률. 운영 기본값 0 (비활성) */
    @Value("${payment.chaos.failure-rate:0}")
    private double chaosFailureRate;

    /**
     * SAGA Orchestration 결제.
     *
     * STEP 1: HMAC 서명 검증 (위변조 방지)
     * STEP 2: 결제 수단 처리 (포인트 차감 또는 카드 결제 또는 복합)
     * STEP 3: 결제 기록 저장 (MySQL @Transactional)
     *
     * 실패 시 역순 보상: 카드 환불 → 포인트 복구 → 재고 복구
     */
    public Payment createPayment(String orderId, String userId, String title,
                                  int quantity, int unitPrice, int pointUsed,
                                  String paymentMethod, String cardId,
                                  String productId) {
        // 멱등성: 같은 orderId로 이미 완료된 결제가 있으면 그대로 반환
        Optional<Payment> existing = paymentRepository.findByOrderIdAndStatus(orderId, "COMPLETED");
        if (existing.isPresent()) {
            log.info("[IDEMPOTENT] 이미 처리된 결제 반환: orderId={}", orderId);
            return existing.get();
        }

        // 이 결제 시도를 식별한다. 포인트 보상 키는 시도 단위여야 하기 때문이다.
        // (같은 주문을 재시도하면 포인트는 다시 차감되므로, 되돌릴 대상도 새로 생긴다)
        String attemptId = UUID.randomUUID().toString().substring(0, 8);

        int totalAmount = quantity * unitPrice;
        int cardAmount = 0;
        String approvalNumber = null;
        boolean pointDeducted = false;
        boolean cardCharged = false;

        // ── STEP 1: HMAC 서명 검증 ──
        String signature = hmacService.sign(orderId, totalAmount);
        if (!hmacService.verify(orderId, totalAmount, signature)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 데이터 위변조 감지");
        }
        log.info("[SAGA] STEP1: HMAC 서명 검증 통과 (orderId={}, amount={})", orderId, totalAmount);

        try {
            // ── STEP 2: 결제 수단 처리 ──
            switch (paymentMethod) {
                case "POINT":
                    if (pointUsed > 0) {
                        pointRestClient.usePoints(userId, pointUsed, title + " 포인트 결제");
                        pointDeducted = true;
                        log.info("[SAGA] STEP2: 포인트 {}P 차감", pointUsed);
                    }
                    break;

                case "CARD":
                    cardAmount = totalAmount;
                    Map<String, Object> cardResult = cardService.processCardPayment(cardId, cardAmount);
                    approvalNumber = (String) cardResult.get("approvalNumber");
                    // PG 응답 서명 검증 — 승인번호 + 금액으로 서명을 재생성하여 PG 응답 위변조 확인
                    String pgSignature = (String) cardResult.get("signature");
                    if (!hmacService.verify(approvalNumber, cardAmount, pgSignature)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PG 응답 서명 불일치 — 위변조 감지");
                    }
                    cardCharged = true;
                    log.info("[SAGA] STEP2: 카드 {}원 결제 (승인번호: {}, PG 서명 검증 통과)", cardAmount, approvalNumber);
                    break;

                case "CARD_AND_POINT":
                    if (pointUsed > 0) {
                        pointRestClient.usePoints(userId, pointUsed, title + " 복합결제 포인트");
                        pointDeducted = true;
                    }
                    cardAmount = totalAmount - pointUsed;
                    if (cardAmount > 0) {
                        Map<String, Object> mixedResult = cardService.processCardPayment(cardId, cardAmount);
                        approvalNumber = (String) mixedResult.get("approvalNumber");
                        String mixedPgSignature = (String) mixedResult.get("signature");
                        if (!hmacService.verify(approvalNumber, cardAmount, mixedPgSignature)) {
                            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PG 응답 서명 불일치 — 위변조 감지");
                        }
                        cardCharged = true;
                    }
                    log.info("[SAGA] STEP2: 포인트 {}P + 카드 {}원 복합결제", pointUsed, cardAmount);
                    break;

                default:
                    if (pointUsed > 0) {
                        pointRestClient.usePoints(userId, pointUsed, title + " 결제");
                        pointDeducted = true;
                    }
                    break;
            }

            int finalAmount = totalAmount - pointUsed - cardAmount;

            // ── 장애 주입 (부하 테스트 전용, 기본 비활성) ──
            // 포인트 차감 후 · 결제 저장 전에 확률적으로 실패시켜 SAGA 보상 경로를 실제로 태운다.
            // 클라이언트(k6) 타임아웃만으로는 서버가 정상 완료해버려서 보상이 한 번도 실행되지 않는다.
            //   PAYMENT_CHAOS_FAILURE_RATE=0.1 docker compose up -d payment-service
            if (chaosFailureRate > 0 && ThreadLocalRandom.current().nextDouble() < chaosFailureRate) {
                throw new IllegalStateException("장애 주입: 결제 저장 전 서버 오류 (부하 테스트)");
            }

            // ── STEP 3: 결제 기록 저장 ──
            Payment payment = new Payment();
            payment.setOrderId(orderId);
            payment.setUserId(userId);
            payment.setTitle(title);
            payment.setQuantity(quantity);
            payment.setUnitPrice(unitPrice);
            payment.setTotalAmount(totalAmount);
            payment.setPointUsed(pointUsed);
            payment.setCardAmount(cardAmount);
            payment.setFinalAmount(finalAmount);
            payment.setStatus("COMPLETED");
            payment.setPaymentMethod(paymentMethod);
            payment.setCardId(cardId);
            payment.setApprovalNumber(approvalNumber);
            payment.setHmacSignature(signature);
            payment.setCreatedAt(new Date());
            payment.setCompletedAt(new Date());

            Payment saved = paymentRepository.save(payment);
            log.info("[SAGA] STEP3: 결제 기록 저장 완료 (paymentId={})", saved.getId());
            return saved;

        } catch (Exception e) {
            // ── SAGA 보상 트랜잭션 + Outbox 재시도 ──
            // 즉시 보상과 Outbox 재시도는 같은 멱등성 키를 쓴다.
            // 즉시 보상이 상대 서비스에서 커밋된 뒤 응답만 유실돼도 재시도가 이중 적용되지 않는다.
            log.warn("[SAGA] 결제 실패 → 보상 시작: {}", e.getMessage());

            // 3. 카드 환불
            if (cardCharged && cardId != null) {
                try {
                    cardService.refundCardPayment(cardId, cardAmount);
                    log.info("[SAGA] 보상: 카드 {}원 환불", cardAmount);
                } catch (Exception ex) {
                    log.error("[SAGA] 보상 실패 → Outbox 저장: 카드 환불");
                    compensationService.saveFailedCompensation(orderId, userId,
                        "CARD_REFUND", cardAmount, cardId, null, ex.getMessage());
                }
            }

            // 2. 포인트 복구 — 시도 단위 키 (재시도할 때마다 차감이 새로 생기므로)
            if (pointDeducted) {
                String key = CompensationService.attemptScopedKey(orderId, attemptId, "POINT_RESTORE");
                try {
                    pointRestClient.cancelPoints(userId, pointUsed, title + " 결제 실패 복구", key);
                    log.info("[SAGA] 보상: 포인트 {}P 복구", pointUsed);
                } catch (Exception ex) {
                    log.error("[SAGA] 보상 실패 → Outbox 저장: 포인트 복구");
                    compensationService.saveFailedCompensation(orderId, userId,
                        "POINT_RESTORE", pointUsed, null, key, ex.getMessage());
                }
            }

            // 1. 재고 복구 — 주문 단위 키 (재고를 차감한 건 주문 1회뿐이므로 복구도 1회)
            if (productId != null) {
                String key = CompensationService.orderScopedKey(orderId, "STOCK_RESTORE");
                try {
                    productRestClient.restoreStock(productId, quantity, key);
                    log.info("[SAGA] 보상: 재고 {}개 복구", quantity);
                } catch (Exception ex) {
                    log.error("[SAGA] 보상 실패 → Outbox 저장: 재고 복구");
                    compensationService.saveFailedCompensation(orderId, userId,
                        "STOCK_RESTORE", quantity, productId, key, ex.getMessage());
                }
            }

            // 0. 주문 적립 포인트 회수 — 주문 단위 키 (적립은 주문 확정 때 한 번만 들어오므로 회수도 1회)
            int earnedPoints = quantity * 100;
            String revokeKey = CompensationService.orderScopedKey(orderId, "POINT_EARN_REVOKE");
            try {
                pointRestClient.usePoints(userId, earnedPoints, title + " 결제 실패 적립 회수", revokeKey);
                log.info("[SAGA] 보상: 적립 포인트 {}P 회수", earnedPoints);
            } catch (Exception ex) {
                log.warn("[SAGA] 적립 회수 실패 → Outbox 저장");
                compensationService.saveFailedCompensation(orderId, userId,
                    "POINT_EARN_REVOKE", earnedPoints, null, revokeKey, ex.getMessage());
            }

            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                "결제 처리 중 오류가 발생했습니다. 차감된 금액과 재고는 자동 복구됩니다.");
        }
    }

    public Payment refundPayment(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "결제 정보를 찾을 수 없습니다."));

        if (!"COMPLETED".equals(payment.getStatus())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "환불 가능한 상태가 아닙니다.");
        }

        if (payment.getPointUsed() > 0) {
            try {
                pointRestClient.cancelPoints(
                    payment.getUserId(), payment.getPointUsed(), payment.getTitle() + " 환불 포인트 복구");
            } catch (Exception e) {
                log.warn("포인트 복구 실패: {}", e.getMessage());
            }
        }

        // 카드 결제 환불
        if (payment.getCardAmount() > 0 && payment.getCardId() != null) {
            try {
                cardService.refundCardPayment(payment.getCardId(), payment.getCardAmount());
            } catch (Exception e) {
                log.warn("카드 환불 실패: {}", e.getMessage());
            }
        }

        payment.setStatus("REFUNDED");
        return paymentRepository.save(payment);
    }

    public List<Payment> getPaymentsByUser(String userId) {
        return paymentRepository.findByUserId(userId);
    }

    public List<Payment> getPaymentsByTitle(String title) {
        return paymentRepository.findByTitle(title);
    }

    public Payment getPaymentByOrderId(String orderId) {
        List<Payment> payments = paymentRepository.findByOrderId(orderId);
        if (payments.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "결제 정보 없음");
        }
        return payments.get(0);
    }

}
