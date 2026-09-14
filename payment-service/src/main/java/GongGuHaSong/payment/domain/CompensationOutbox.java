package GongGuHaSong.payment.domain;

import lombok.Data;

import javax.persistence.*;
import java.util.Date;

@Data
@Entity
@Table(name = "compensation_outbox")
public class CompensationOutbox {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String orderId;
    private String userId;
    private String type;          // POINT_RESTORE, CARD_REFUND, STOCK_RESTORE, POINT_EARN_PENDING/CONFIRM/CANCEL
    private int amount;
    private String targetId;      // cardId, productId, 또는 적립 이벤트의 paymentId
    private String compensationKey;  // 즉시 보상이 사용한 멱등성 키 — 재시도가 그대로 재사용한다
    private String status;        // PENDING, COMPLETED, FAILED
    private int retryCount;
    private String errorMessage;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;

    @Temporal(TemporalType.TIMESTAMP)
    private Date completedAt;
}
