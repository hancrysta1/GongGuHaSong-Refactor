package GongGuHaSong.payment.event;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 주문 적립 이벤트 — point-service가 구독한다.
 *
 * PENDING: 결제 완료 → 적립 예정 (사용 불가)
 * CONFIRM: 공구 성사 → 예정분을 사용 가능 포인트로 전환
 * CANCEL : 환불 · 공구 미달성 → 예정분 삭제
 *
 * 적립은 공구가 성사돼야 확정된다. 결제 완료는 환불과 미달성으로 뒤집힐 수 있어서,
 * 그 시점에 사용 가능 포인트로 주면 사용자가 먼저 써버린 뒤 회수할 방법이 없다.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class PointEarnEvent {
    private String action;
    private Long paymentId;
    private String orderId;
    private String userId;
    private int points;
}
