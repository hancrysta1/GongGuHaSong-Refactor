package GongGuHaSong.order.web;

import GongGuHaSong.order.client.ProductServiceClient;
import GongGuHaSong.order.domain.Registration;
import GongGuHaSong.order.repository.RegistrationRepository;
import GongGuHaSong.order.service.OrderEventProducer;
import GongGuHaSong.order.web.dto.OrderEvent;
import GongGuHaSong.order.web.dto.RegistrationSaveDto;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

@Slf4j
@RequiredArgsConstructor
@RestController
public class RegistrationController {

    private final RegistrationRepository registrationRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final OrderEventProducer orderEventProducer;
    private final ProductServiceClient productServiceClient;

    @GetMapping("/order")
    public List<Registration> findAll(@RequestParam String title) {
        return registrationRepository.findByTitle(title);
    }

    @GetMapping("/order/all")
    public List<Registration> findAll() {
        return registrationRepository.findAll();
    }

    @GetMapping("/order/count")
    public int count(@RequestParam String title) {
        List<Registration> registrationList = registrationRepository.findByTitle(title);
        int total = 0;
        for (Registration r : registrationList) {
            total += r.getTotal_Count();
        }
        return total;
    }

    @PostMapping("/order")
    public Registration save(@RequestBody RegistrationSaveDto dto, @RequestParam String title) {
        // 재고 확인
        List<Map<String, Object>> products = productServiceClient.findByTitle(title);
        if (products.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "상품을 찾을 수 없습니다.");
        }

        Map<String, Object> product = products.get(0);
        int stock = ((Number) product.get("stock")).intValue();
        String productId = (String) product.get("_id");

        // 여기서의 재고 확인은 빠르게 거절하기 위한 힌트일 뿐이다.
        // 조회 시점과 차감 시점 사이는 항상 벌어지므로, 실제 보장은 product-service의 원자적 차감이 한다.
        if (stock < dto.getTotal_Count()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "재고가 부족합니다");
        }

        // 재고 차감이 먼저다.
        // 주문을 먼저 저장하면 재고 부족으로 차감이 실패해도 주문 레코드가 남아 (주문 수 > 재고)가 된다.
        try {
            productServiceClient.decrementStock(productId, dto.getTotal_Count());
        } catch (FeignException e) {
            if (e.status() == HttpStatus.BAD_REQUEST.value()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "재고가 부족합니다");
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "재고 차감 실패");
        }

        // 주문 저장 — 실패하면 차감한 재고를 되돌린다
        Registration registration;
        try {
            registration = registrationRepository.save(dto.toEntity(title));
        } catch (Exception e) {
            log.error("주문 저장 실패 → 재고 {}개 복구: title={}, error={}",
                dto.getTotal_Count(), title, e.getMessage());
            productServiceClient.restoreStock(productId, dto.getTotal_Count(),
                "order-fail:" + UUID.randomUUID());
            throw e;
        }

        // Kafka 이벤트 발행 (검색 랭킹, 재고 동기화를 각 서비스가 구독. 포인트 적립은 결제 완료 시 예정, 공구 성사 시 확정)
        OrderEvent event = new OrderEvent(
            registration.get_id(),
            title,
            registration.getUserId(),
            registration.getTotal_Count(),
            "CONFIRMED",
            new Date()
        );
        orderEventProducer.sendOrderEvent(event);

        // WebSocket으로 클라이언트에 실시간 알림
        messagingTemplate.convertAndSend("/topic/orders", event);
        messagingTemplate.convertAndSend("/topic/orders/" + title, event);

        return registration;
    }
}
