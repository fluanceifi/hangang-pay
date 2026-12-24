package family.fisa.hangangpaybank.domain.blockchainoutbox.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;

import family.fisa.hangangpaybank.domain.blockchainoutbox.entity.BlockchainOrderingState;
import family.fisa.hangangpaybank.domain.blockchainoutbox.repository.jpa.BlockchainOrderingStateJpaRepository;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BlockchainOrderingSequenceAllocatorTest {

    @Mock private BlockchainOrderingStateJpaRepository repository;

    private BlockchainOrderingSequenceAllocator allocator;

    @BeforeEach
    void setUp() {
        allocator = new BlockchainOrderingSequenceAllocator(repository);
    }

    @Test
    @DisplayName("ordering state를 잠그기 전에 먼저 만들어, 처음 쓰는 key도 seq=1을 발급한다")
    void allocateCreatesStateBeforeLocking() {
        given(repository.findByOrderingKeyWithLock("0xuser"))
                .willReturn(Optional.of(orderingState(1L)));

        Long seq = allocator.allocate("0xuser");

        assertThat(seq).isEqualTo(1L);
        InOrder inOrder = inOrder(repository);
        inOrder.verify(repository).createIfAbsent(eq("0xuser"), any());
        inOrder.verify(repository).findByOrderingKeyWithLock("0xuser");
    }

    @Test
    @DisplayName("ordering state가 이미 있으면 nextSeqNo를 발급하고 증가시킨다")
    void allocateReturnsNextSeqNoFromExistingState() {
        BlockchainOrderingState existing = orderingState(5L);
        given(repository.findByOrderingKeyWithLock("0xuser")).willReturn(Optional.of(existing));

        Long seq = allocator.allocate("0xuser");

        assertThat(seq).isEqualTo(5L);
        assertThat(existing.getNextSeqNo()).isEqualTo(6L);
    }

    @Test
    @DisplayName("같은 orderingKey로 여러 번 allocate하면 seq가 순서대로 증가한다")
    void allocateIncrementsSeqNoOnEachCall() {
        BlockchainOrderingState state = orderingState(1L);
        given(repository.findByOrderingKeyWithLock("0xuser")).willReturn(Optional.of(state));

        Long seq1 = allocator.allocate("0xuser");
        Long seq2 = allocator.allocate("0xuser");
        Long seq3 = allocator.allocate("0xuser");

        assertThat(seq1).isEqualTo(1L);
        assertThat(seq2).isEqualTo(2L);
        assertThat(seq3).isEqualTo(3L);
    }

    private static BlockchainOrderingState orderingState(Long nextSeqNo) {
        return BlockchainOrderingState.builder()
                .orderingKey("0xuser")
                .nextSeqNo(nextSeqNo)
                .lastCompletedSeqNo(nextSeqNo - 1)
                .build();
    }
}
