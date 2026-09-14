package GongGuHaSong.payment.service;

import GongGuHaSong.payment.client.ProductRestClient;
import GongGuHaSong.payment.domain.GroupBuySettlement;
import GongGuHaSong.payment.domain.Payment;
import GongGuHaSong.payment.repository.GroupBuySettlementRepository;
import GongGuHaSong.payment.repository.PaymentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;

/**
 * 공구 마감 판정 배치.
 *
 * 마감일(finishDate)이 지난 공구마다 결제 완료 수량을 모아 최소 수량(min_count)과 비교한다.
 * - 달성: 남은 COMPLETED 결제를 SETTLED로 옮기고 적립 예정분을 확정
 * - 미달성: 남은 COMPLETED 결제를 전원 환불
 *
 * 판정은 공구당 한 번(유니크)이고, 처리는 매 회차 "아직 COMPLETED인 결제"만 대상으로 다시 돈다.
 * 그래서 중간에 멈춰도 다음 회차가 이어서 처리하고, 판정 뒤 늦게 들어온 결제도 같은 결과로 정리된다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GroupBuySettlementService {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final List<String> PAID = List.of(PaymentStateService.COMPLETED, PaymentStateService.SETTLED);

    private final ProductRestClient productRestClient;
    private final PaymentRepository paymentRepository;
    private final GroupBuySettlementRepository settlementRepository;
    private final PaymentStateService paymentStateService;

    // 시각을 지정한 작업은 시간대를 함께 적는다 — 컨테이너가 UTC라 빠뜨리면 9시간 어긋난다
    @Scheduled(cron = "${groupbuy.settlement.cron:0 */5 * * * *}", zone = "Asia/Seoul")
    public void scheduledRun() {
        Map<String, Object> report = runOnce(Instant.now());
        if ((int) report.get("judged") > 0 || (int) report.get("settled") > 0 || (int) report.get("refunded") > 0) {
            log.info("[SETTLEMENT] {}", report);
        }
    }

    public Map<String, Object> runOnce(Instant now) {
        int judged = 0, settled = 0, refunded = 0;
        List<Map<String, Object>> results = new ArrayList<>();

        for (Map<String, Object> sell : productRestClient.findAllSells()) {
            Instant deadline = deadlineOf(sell.get("finishDate"));
            if (deadline == null || now.isBefore(deadline)) {
                continue;
            }
            String productId = (String) sell.get("_id");

            GroupBuySettlement settlement = settlementRepository.findByProductId(productId).orElse(null);
            if (settlement == null) {
                settlement = judge(productId, sell, deadline, now);
                judged++;
            }

            boolean succeeded = "SUCCEEDED".equals(settlement.getResult());
            for (Payment payment : paymentRepository.findByProductIdAndStatusIn(
                    productId, List.of(PaymentStateService.COMPLETED))) {
                if (succeeded) {
                    if (paymentStateService.settle(payment)) settled++;
                } else {
                    if (paymentStateService.refund(payment, "공구 미달성")) refunded++;
                }
            }
            results.add(Map.of("productId", productId, "result", settlement.getResult(),
                "paidQuantity", settlement.getPaidQuantity(), "minCount", settlement.getMinCount()));
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("judged", judged);
        report.put("settled", settled);
        report.put("refunded", refunded);
        report.put("closedGroupBuys", results);
        return report;
    }

    private GroupBuySettlement judge(String productId, Map<String, Object> sell, Instant deadline, Instant now) {
        int minCount = ((Number) sell.getOrDefault("min_count", 0)).intValue();
        int paidQuantity = paymentRepository.findByProductIdAndStatusIn(productId, PAID).stream()
            .mapToInt(Payment::getQuantity).sum();

        GroupBuySettlement settlement = new GroupBuySettlement();
        settlement.setProductId(productId);
        settlement.setTitle((String) sell.get("title"));
        settlement.setMinCount(minCount);
        settlement.setPaidQuantity(paidQuantity);
        settlement.setResult(paidQuantity >= minCount ? "SUCCEEDED" : "FAILED");
        settlement.setDeadline(Date.from(deadline));
        settlement.setJudgedAt(Date.from(now));
        try {
            settlement = settlementRepository.save(settlement);
        } catch (DataIntegrityViolationException e) {
            // 다른 인스턴스가 먼저 판정했다 — 그 결과를 따른다
            return settlementRepository.findByProductId(productId).orElseThrow(() -> e);
        }
        log.info("[SETTLEMENT] 판정: productId={}, title={}, 결제수량={}/{}, 결과={}",
            productId, settlement.getTitle(), paidQuantity, minCount, settlement.getResult());
        return settlement;
    }

    /**
     * 마감일은 날짜 입력이라 "그날까지 판매"로 본다. 마감일(KST 날짜) 다음 날 00:00 KST가 판정 시각이다.
     */
    static Instant deadlineOf(Object finishDate) {
        if (finishDate == null) {
            return null;
        }
        Instant instant = finishDate instanceof Number
            ? Instant.ofEpochMilli(((Number) finishDate).longValue())
            : OffsetDateTime.parse(finishDate.toString()).toInstant();
        return instant.atZone(KST).toLocalDate().plusDays(1).atStartOfDay(KST).toInstant();
    }
}
