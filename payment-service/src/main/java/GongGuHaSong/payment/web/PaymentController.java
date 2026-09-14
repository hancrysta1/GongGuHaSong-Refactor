package GongGuHaSong.payment.web;

import GongGuHaSong.payment.domain.Payment;
import GongGuHaSong.payment.service.GroupBuySettlementService;
import GongGuHaSong.payment.service.PaymentService;
import GongGuHaSong.payment.web.dto.PaymentCreateDto;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RequiredArgsConstructor
@RestController
@RequestMapping("/payment")
public class PaymentController {

    private final PaymentService paymentService;
    private final GroupBuySettlementService groupBuySettlementService;

    @PostMapping
    public Payment createPayment(@RequestBody PaymentCreateDto dto) {
        return paymentService.createPayment(
            dto.getOrderId(),
            dto.getUserId(),
            dto.getTitle(),
            dto.getQuantity(),
            dto.getUnitPrice(),
            dto.getPointUsed(),
            dto.getPaymentMethod(),
            dto.getCardId(),
            dto.getProductId()
        );
    }

    @PostMapping("/refund/{paymentId}")
    public Payment refundPayment(@PathVariable Long paymentId) {
        return paymentService.refundPayment(paymentId);
    }

    @GetMapping("/user/{userId}")
    public List<Payment> getPaymentsByUser(@PathVariable String userId) {
        return paymentService.getPaymentsByUser(userId);
    }

    @GetMapping("/product/{title}")
    public List<Payment> getPaymentsByTitle(@PathVariable String title) {
        return paymentService.getPaymentsByTitle(title);
    }

    /** 마감 판정 배치 수동 실행 — 스케줄(5분)을 기다리지 않고 결과를 응답으로 확인한다 */
    @PostMapping("/settlement/run")
    public Map<String, Object> runSettlement() {
        return groupBuySettlementService.runOnce(Instant.now());
    }

    @GetMapping("/order/{orderId}")
    public Payment getPaymentByOrderId(@PathVariable String orderId) {
        return paymentService.getPaymentByOrderId(orderId);
    }

}
