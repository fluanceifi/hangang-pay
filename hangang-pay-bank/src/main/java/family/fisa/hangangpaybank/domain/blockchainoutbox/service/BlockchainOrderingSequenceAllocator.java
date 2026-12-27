package family.fisa.hangangpaybank.domain.blockchainoutbox.service;

import family.fisa.hangangpaybank.domain.blockchainoutbox.entity.BlockchainOrderingState;
import family.fisa.hangangpaybank.domain.blockchainoutbox.repository.jpa.BlockchainOrderingStateJpaRepository;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ordering_key 단위로 seq_no를 원자적으로 발급한다.
 *
 * <p>같은 ordering_key(사용자 지갑 주소)에 대해 비관적 락을 걸고 nextSeqNo를 증가시켜, 동시 요청이 들어와도 seq_no가 중복·역전되지 않도록
 * 보장한다.
 */
@Component
@RequiredArgsConstructor
public class BlockchainOrderingSequenceAllocator {

    private final BlockchainOrderingStateJpaRepository repository;

    /**
     * 주어진 ordering_key에 대한 다음 seq_no를 발급한다.
     *
     * <p>state row가 없으면 먼저 만들고(seq=1부터 시작), 비관적 락으로 조회한 뒤 nextSeqNo를 반환하고 1 증가시킨다.
     */
    public Long allocate(String orderingKey) {
        repository.createIfAbsent(orderingKey, LocalDateTime.now());
        return repository
                .findByOrderingKeyWithLock(orderingKey)
                .map(BlockchainOrderingState::issueNextSeqNo)
                .orElseThrow();
    }
}
