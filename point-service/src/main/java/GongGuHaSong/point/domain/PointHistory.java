package GongGuHaSong.point.domain;

import lombok.Data;

import javax.persistence.*;
import java.util.Date;

@Data
@Entity
@Table(name = "point_history",
       uniqueConstraints = @UniqueConstraint(
           name = "uk_point_history_idempotency", columnNames = "idempotency_key"))
public class PointHistory {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String userId;

    private int amount;
    private String type; // EARN, USE, CANCEL, EARN_PENDING, EARN_PENDING_CANCEL
    private String description;

    /**
     * 보상 요청 멱등성 키 — "{orderId}:{보상 타입}" 형식.
     * 같은 키가 이미 적용됐으면 잔액을 다시 건드리지 않는다.
     * 일반 적립/차감은 null (유니크 제약은 NULL을 중복으로 보지 않는다).
     */
    @Column(name = "idempotency_key")
    private String idempotencyKey;

    @Temporal(TemporalType.TIMESTAMP)
    private Date createdAt;
}
