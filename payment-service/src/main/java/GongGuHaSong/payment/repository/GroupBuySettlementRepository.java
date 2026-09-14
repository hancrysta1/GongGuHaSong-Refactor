package GongGuHaSong.payment.repository;

import GongGuHaSong.payment.domain.GroupBuySettlement;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface GroupBuySettlementRepository extends JpaRepository<GroupBuySettlement, Long> {
    Optional<GroupBuySettlement> findByProductId(String productId);
}
