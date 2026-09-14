package GongGuHaSong.product.web;

import GongGuHaSong.product.domain.Sell;
import GongGuHaSong.product.event.ProductEventProducer;
import GongGuHaSong.product.repository.SellRepository;
import GongGuHaSong.product.service.ProductCacheService;
import GongGuHaSong.product.web.dto.SellSaveDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Slf4j
@RequiredArgsConstructor
@RestController
public class SellController {

    private final SellRepository sellRepository;
    private final ProductCacheService productCacheService;
    private final ProductEventProducer productEventProducer;
    private final MongoTemplate mongoTemplate;

    @GetMapping("/sell")
    public List<Sell> findByTitle(@RequestParam String title) {
        return sellRepository.findByTitle(title);
    }

    @GetMapping("/sell/{id}")
    public Sell findById(@PathVariable String id) {
        // Check Redis cache first
        Sell cached = productCacheService.getCachedProduct(id);
        if (cached != null) {
            return cached;
        }

        Sell sell = sellRepository.findById(id).orElseThrow(() ->
            new ResponseStatusException(HttpStatus.NOT_FOUND, "공구를 찾을 수 없습니다."));

        // Cache the result
        productCacheService.cacheProduct(sell);
        return sell;
    }

    @GetMapping("/sell/{id}/order-count")
    public int getOrderCount(@PathVariable String id) {
        Sell sell = sellRepository.findById(id).orElseThrow(() ->
            new ResponseStatusException(HttpStatus.NOT_FOUND, "공구를 찾을 수 없습니다."));
        return productCacheService.getOrderCount(sell.getTitle());
    }

    @PostMapping("/sell/{id}/stock")
    public Sell decrementStock(@PathVariable String id, @RequestParam int amount) {
        // MongoDB findAndModify: 조회 + 재고 체크 + 차감을 원자적으로 처리
        // stock >= amount 조건에 맞는 문서를 찾아서 한 번에 -amount
        Query query = Query.query(Criteria.where("_id").is(id).and("stock").gte(amount));
        Update update = new Update().inc("stock", -amount);
        Sell result = mongoTemplate.findAndModify(query, update,
            FindAndModifyOptions.options().returnNew(true), Sell.class);

        if (result == null) {
            // 문서가 없거나 재고 부족
            Sell sell = sellRepository.findById(id).orElse(null);
            if (sell == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "공구를 찾을 수 없습니다.");
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "재고가 부족합니다. (현재 재고: " + sell.getStock() + "개, 요청 수량: " + amount + "개)");
        }

        productCacheService.evictProduct(id);
        return result;
    }

    /**
     * 재고 복구 — SAGA 보상.
     *
     * 차감과 마찬가지로 findAndModify 한 번으로 끝낸다. 조회 후 save 하면
     * 동시 복구끼리 서로를 덮어써서 차감 때와 같은 race condition이 생긴다.
     *
     * restoreKey를 주면 멱등이다. 이미 적용한 키는 조건(ne)에 걸려 매칭되지 않으므로
     * Outbox가 같은 복구를 다시 보내도 재고가 두 번 늘어나지 않는다.
     */
    @PostMapping("/sell/{id}/stock/restore")
    public Sell restoreStock(@PathVariable String id, @RequestParam int amount,
                             @RequestParam(required = false) String restoreKey) {
        Criteria criteria = Criteria.where("_id").is(id);
        Update update = new Update().inc("stock", amount);
        if (restoreKey != null) {
            criteria = criteria.and("restoredKeys").ne(restoreKey);
            update.push("restoredKeys", restoreKey);
        }
        Sell result = mongoTemplate.findAndModify(Query.query(criteria), update,
            FindAndModifyOptions.options().returnNew(true), Sell.class);

        if (result == null) {
            // 문서가 없거나, 이미 적용된 복구 요청이다
            Sell sell = sellRepository.findById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "공구를 찾을 수 없습니다."));
            log.info("[IDEMPOTENT] 이미 적용된 재고 복구 — 재고 변경 없음: restoreKey={}", restoreKey);
            return sell;
        }

        productCacheService.evictProduct(id);
        return result;
    }

    @PutMapping("/sell/{id}")
    public Sell update(@PathVariable String id, @RequestBody SellSaveDto dto) {
        Sell existingSell = sellRepository.findById(id).orElseThrow(() ->
            new ResponseStatusException(HttpStatus.NOT_FOUND, "공구를 찾을 수 없습니다."));

        if (dto.getStock() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "재고는 0 이상이어야 합니다.");
        }

        existingSell.setTitle(dto.getTitle());
        existingSell.setPrice(dto.getPrice());
        existingSell.setMin_count(dto.getMin_count());
        existingSell.setStock(dto.getStock());
        existingSell.setInfo(dto.getInfo());
        existingSell.setStartDate(dto.getStartDate());
        existingSell.setFinishDate(dto.getFinishDate());
        existingSell.setStartResearch(dto.getStartResearch());
        existingSell.setFinishResearch(dto.getFinishResearch());
        existingSell.setNotice(dto.getNotice());
        existingSell.setCategory(dto.getCategory());
        existingSell.setMainPhoto(dto.getMainPhoto());
        existingSell.setSizePhoto(dto.getSizePhoto());
        existingSell.setAccountName(dto.getAccountName());
        existingSell.setAccount(dto.getAccount());

        Sell saved = sellRepository.save(existingSell);

        // Evict cache on update
        productCacheService.evictProduct(id);

        // ES 재인덱싱을 위한 이벤트 발행
        productEventProducer.sendProductEvent(saved, "UPDATED");

        return saved;
    }

    @GetMapping("/sell/all")
    public List<Sell> findAll() {
        return sellRepository.findAll();
    }

    @PostMapping("/sell")
    public Sell save(@RequestBody SellSaveDto dto) {
        String title = dto.getTitle();
        String managerId = dto.getManagerId();
        int stock = dto.getStock();

        if (stock < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "재고는 0 이상이어야 합니다. (현재 재고: " + stock + "개)");
        }

        List<Sell> existing = sellRepository.findByTitleAndManagerId(title, managerId);
        if (existing.isEmpty()) {
            Sell saved = sellRepository.save(dto.toEntity());

            // Cache the newly created product
            productCacheService.cacheProduct(saved);

            // ES 인덱싱을 위한 이벤트 발행
            productEventProducer.sendProductEvent(saved, "CREATED");

            return saved;
        }

        throw new ResponseStatusException(HttpStatus.CONFLICT,
            "이미 동일한 제목의 공구가 등록되어 있습니다. (판매자: " + managerId + ", 제목: " + title + ")");
    }
}
