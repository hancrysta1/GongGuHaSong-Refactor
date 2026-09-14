package GongGuHaSong.payment.client;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class ProductRestClient {

    private final RestTemplate restTemplate;
    private final String productServiceUrl;

    public ProductRestClient(
            @Value("${product-service.url:http://product-service:8082}") String productServiceUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        this.restTemplate = new RestTemplate(factory);
        this.productServiceUrl = productServiceUrl;
    }

    /** 마감 판정 배치용 — 전체 공구 목록 (_id, title, min_count, finishDate) */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> findAllSells() {
        Map<String, Object>[] sells = restTemplate.getForObject(productServiceUrl + "/sell/all", Map[].class);
        return sells == null ? Collections.emptyList() : Arrays.asList(sells);
    }

    public void restoreStock(String productId, int amount) {
        restoreStock(productId, amount, null);
    }

    /**
     * @param restoreKey 복구 요청의 멱등성 키. 같은 키로 다시 들어오면 product-service가
     *                   재고를 다시 늘리지 않는다 (Outbox 재시도 중복 발송 방어).
     */
    public void restoreStock(String productId, int amount, String restoreKey) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setConnection("close");
            HttpEntity<?> entity = new HttpEntity<>(headers);
            String url = productServiceUrl + "/sell/" + productId + "/stock/restore?amount=" + amount;
            if (restoreKey != null) {
                url += "&restoreKey=" + restoreKey;
            }
            restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            log.info("재고 복구 완료: productId={}, amount={}", productId, amount);
        } catch (Exception e) {
            // 여기서 삼키면 호출부의 catch가 동작하지 않아 Outbox에 적재되지 않는다 → 다시 던진다
            log.error("재고 복구 실패: productId={}, amount={}, error={}", productId, amount, e.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "재고 복구 실패");
        }
    }
}
