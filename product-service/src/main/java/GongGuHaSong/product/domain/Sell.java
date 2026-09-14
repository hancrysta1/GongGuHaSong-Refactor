package GongGuHaSong.product.domain;

import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.Date;
import java.util.List;

@Data
@Document(collection = "sell")
public class Sell {
    @Id
    private String _id;
    private String title;
    private String managerId;
    private int price;
    private int min_count;
    private int stock;
    private String info;
    private Date startDate;
    private Date finishDate;
    private Date startResearch;
    private Date finishResearch;
    private String notice;
    private String category;
    private String mainPhoto;
    private String sizePhoto;
    private String accountName;
    private String account;

    /**
     * 이미 적용한 재고 복구 요청의 멱등성 키 목록.
     * Outbox가 같은 복구를 다시 보내도 재고가 두 번 늘어나지 않도록 하는 근거 데이터.
     * 보상이 실패한 주문에서만 쌓이므로 정상 주문에서는 늘어나지 않는다.
     */
    private List<String> restoredKeys;
}
