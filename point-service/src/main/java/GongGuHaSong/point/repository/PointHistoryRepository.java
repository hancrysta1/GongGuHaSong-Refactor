package GongGuHaSong.point.repository;

import GongGuHaSong.point.domain.PointHistory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PointHistoryRepository extends JpaRepository<PointHistory, Long> {
    List<PointHistory> findByUserIdOrderByCreatedAtDesc(String userId);

    Optional<PointHistory> findByIdempotencyKey(String idempotencyKey);
}
