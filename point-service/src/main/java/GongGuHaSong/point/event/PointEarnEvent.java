package GongGuHaSong.point.event;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class PointEarnEvent {
    private String action;      // PENDING, CONFIRM, CANCEL
    private Long paymentId;
    private String orderId;
    private String userId;
    private int points;
}
