package GongGuHaSong.point.service;

import GongGuHaSong.point.domain.Point;
import GongGuHaSong.point.domain.PointHistory;
import GongGuHaSong.point.repository.PointHistoryRepository;
import GongGuHaSong.point.repository.PointRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Date;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class PointService {

    private final PointRepository pointRepository;
    private final PointHistoryRepository pointHistoryRepository;
    private final PointCacheService pointCacheService;

    @Transactional(readOnly = true)
    public Point getPoint(String userId) {
        Integer cachedBalance = pointCacheService.getCachedPoint(userId);
        if (cachedBalance != null) {
            Point cachedPoint = pointRepository.findByUserId(userId).orElse(null);
            if (cachedPoint != null) return cachedPoint;
        }

        Point point = pointRepository.findByUserId(userId)
            .orElseGet(() -> {
                Point newPoint = new Point();
                newPoint.setUserId(userId);
                newPoint.setTotalPoints(0);
                newPoint.setAvailablePoints(0);
                return pointRepository.save(newPoint);
            });

        pointCacheService.cachePoint(userId, point.getAvailablePoints());
        return point;
    }

    @Transactional
    public Point earnPoints(String userId, int amount, String description) {
        Point point = pointRepository.findByUserIdForUpdate(userId)
            .orElseGet(() -> {
                Point newPoint = new Point();
                newPoint.setUserId(userId);
                newPoint.setTotalPoints(0);
                newPoint.setAvailablePoints(0);
                return pointRepository.save(newPoint);
            });

        point.setTotalPoints(point.getTotalPoints() + amount);
        point.setAvailablePoints(point.getAvailablePoints() + amount);
        // JPA dirty checking으로 자동 UPDATE

        PointHistory history = new PointHistory();
        history.setUserId(userId);
        history.setAmount(amount);
        history.setType("EARN");
        history.setDescription(description);
        history.setCreatedAt(new Date());
        pointHistoryRepository.save(history);

        pointCacheService.evictPoint(userId);
        return point;
    }

    /**
     * 포인트 차감 — SELECT FOR UPDATE (비관적 락)
     *
     * MySQL에서 하나의 트랜잭션 안에서:
     * 1. SELECT ... FOR UPDATE → 해당 행에 배타 락 획득 (다른 트랜잭션 대기)
     * 2. 잔액 검증
     * 3. UPDATE (차감)
     * 4. INSERT (이력)
     * 5. COMMIT → 전부 성공 or 전부 롤백
     *
     * MongoDB findAndModify와 달리, 차감 + 이력이 하나의 트랜잭션으로 묶임
     */
    @Transactional
    public Point usePoints(String userId, int amount, String description) {
        return usePoints(userId, amount, description, null);
    }

    @Transactional
    public Point usePoints(String userId, int amount, String description, String idempotencyKey) {
        // SELECT ... FOR UPDATE: 행 잠금
        Point point = pointRepository.findByUserIdForUpdate(userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "포인트 정보 없음"));

        if (isAlreadyApplied(idempotencyKey)) {
            return point;
        }

        if (point.getAvailablePoints() < amount) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "포인트가 부족합니다. (보유: " + point.getAvailablePoints() + "P, 사용: " + amount + "P)");
        }

        point.setAvailablePoints(point.getAvailablePoints() - amount);
        // JPA dirty checking → UPDATE 자동 실행

        PointHistory history = new PointHistory();
        history.setUserId(userId);
        history.setAmount(-amount);
        history.setType("USE");
        history.setDescription(description);
        history.setIdempotencyKey(idempotencyKey);
        history.setCreatedAt(new Date());
        pointHistoryRepository.save(history);
        // ↑ 이 INSERT도 같은 트랜잭션 — 실패 시 위 UPDATE도 롤백됨
        // idempotency_key 유니크 제약이 최후 방어선 — 중복이면 INSERT가 실패하고 차감도 롤백된다

        pointCacheService.evictPoint(userId);
        return point;
    }

    /**
     * 포인트 복구 — SAGA 보상 트랜잭션
     */
    @Transactional
    public Point cancelPoints(String userId, int amount, String description) {
        return cancelPoints(userId, amount, description, null);
    }

    /**
     * 포인트 복구 — SAGA 보상 트랜잭션 (멱등)
     *
     * Outbox 재시도는 "point-service에서 커밋됐지만 응답만 유실된" 경우에도 다시 들어온다.
     * idempotencyKey가 이미 적용돼 있으면 잔액을 건드리지 않고 현재 잔액을 그대로 돌려준다.
     */
    @Transactional
    public Point cancelPoints(String userId, int amount, String description, String idempotencyKey) {
        Point point = pointRepository.findByUserIdForUpdate(userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "포인트 정보 없음"));

        if (isAlreadyApplied(idempotencyKey)) {
            return point;
        }

        point.setTotalPoints(point.getTotalPoints() + amount);
        point.setAvailablePoints(point.getAvailablePoints() + amount);

        PointHistory history = new PointHistory();
        history.setUserId(userId);
        history.setAmount(amount);
        history.setType("CANCEL");
        history.setDescription(description);
        history.setIdempotencyKey(idempotencyKey);
        history.setCreatedAt(new Date());
        pointHistoryRepository.save(history);

        pointCacheService.evictPoint(userId);
        return point;
    }

    /**
     * 이 보상 요청이 이미 적용됐는지 확인한다.
     *
     * 반드시 SELECT FOR UPDATE로 행 잠금을 잡은 뒤에 호출해야 한다.
     * 같은 키의 중복 요청은 같은 userId 행을 두고 직렬화되므로,
     * 잠금을 얻은 시점에는 앞선 요청이 남긴 이력이 이미 커밋돼 있다.
     */
    private boolean isAlreadyApplied(String idempotencyKey) {
        if (idempotencyKey == null) {
            return false;
        }
        boolean applied = pointHistoryRepository.findByIdempotencyKey(idempotencyKey).isPresent();
        if (applied) {
            log.info("[IDEMPOTENT] 이미 적용된 보상 — 잔액 변경 없음: key={}", idempotencyKey);
        }
        return applied;
    }

    @Transactional(readOnly = true)
    public List<PointHistory> getHistory(String userId) {
        return pointHistoryRepository.findByUserIdOrderByCreatedAtDesc(userId);
    }
}
