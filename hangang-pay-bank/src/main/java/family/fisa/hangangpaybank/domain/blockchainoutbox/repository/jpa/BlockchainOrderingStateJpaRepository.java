package family.fisa.hangangpaybank.domain.blockchainoutbox.repository.jpa;

import family.fisa.hangangpaybank.domain.blockchainoutbox.entity.BlockchainOrderingState;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface BlockchainOrderingStateJpaRepository
        extends JpaRepository<BlockchainOrderingState, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from BlockchainOrderingState s where s.orderingKey = :orderingKey")
    Optional<BlockchainOrderingState> findByOrderingKeyWithLock(
            @Param("orderingKey") String orderingKey);

    /**
     * 없으면 seq=1부터 발급하도록 만들고, 있으면 그대로 둔다.
     *
     * <p>있는지 잠금 조회로 먼저 확인하면, 행이 없을 때 InnoDB가 빈 구간을 잠근다. 처음 결제하는 지갑 둘이 같은 구간을 함께 잠근 뒤 서로의 삽입을 기다려
     * 교착이 된다.
     */
    @Modifying
    @Query(
            value =
                    "INSERT INTO blockchain_ordering_state"
                            + " (ordering_key, next_seq_no, last_completed_seq_no, created_at, updated_at)"
                            + " VALUES (:orderingKey, 1, 0, :now, :now)"
                            + " ON DUPLICATE KEY UPDATE ordering_key = ordering_key",
            nativeQuery = true)
    void createIfAbsent(@Param("orderingKey") String orderingKey, @Param("now") LocalDateTime now);
}
