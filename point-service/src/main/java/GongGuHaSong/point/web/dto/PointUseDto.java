package GongGuHaSong.point.web.dto;

import lombok.Data;

@Data
public class PointUseDto {
    private String userId;
    private int amount;
    private String description;

    /** 보상 요청 멱등성 키 (선택). 재시도 중복 발송을 막는다. */
    private String idempotencyKey;
}
