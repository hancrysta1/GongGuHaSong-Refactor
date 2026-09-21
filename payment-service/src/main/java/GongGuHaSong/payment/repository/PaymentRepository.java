package GongGuHaSong.payment.repository;

import GongGuHaSong.payment.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository extends JpaRepository<Payment, Long> {
    List<Payment> findByUserId(String userId);
    List<Payment> findByOrderId(String orderId);
    List<Payment> findByTitle(String title);
    Optional<Payment> findFirstByOrderIdAndStatusIn(String orderId, Collection<String> statuses);
    List<Payment> findByProductIdAndStatusIn(String productId, Collection<String> statuses);

    /**
     * 조건부 상태 전이 — 읽고 검사하고 쓰는 세 단계를 UPDATE 한 번으로 합친다.
     * 배치의 성사 처리와 사용자 환불이 같은 결제를 동시에 잡아도 from 상태를 먼저 바꾼 한쪽만 1을 받는다.
     */
    @Modifying(clearAutomatically = true)
    @Query("update Payment p set p.status = :to where p.id = :id and p.status = :from")
    int transitionStatus(@Param("id") Long id, @Param("from") String from, @Param("to") String to);
}
