package GongGuHaSong.payment.domain;

import lombok.Data;

import javax.persistence.*;
import java.util.Date;

/**
 * 공구 마감 판정 결과. 공구당 한 번만 판정한다 (productId 유니크).
 * 판정 뒤에도 배치는 그 공구에 남은 COMPLETED 결제를 결과에 따라 계속 처리한다.
 */
@Data
@Entity
@Table(name = "group_buy_settlement",
       uniqueConstraints = @UniqueConstraint(name = "uk_settlement_product", columnNames = "product_id"))
public class GroupBuySettlement {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "product_id", nullable = false)
    private String productId;
    private String title;
    private int minCount;
    private int paidQuantity;     // 판정 시점의 결제 완료 수량 합
    private String result;        // SUCCEEDED, FAILED

    @Temporal(TemporalType.TIMESTAMP)
    private Date deadline;        // 마감일 다음 날 00:00 (KST)

    @Temporal(TemporalType.TIMESTAMP)
    private Date judgedAt;
}
