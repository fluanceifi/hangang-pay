package family.fisa.hangangpay.domain.transaction.scheduler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

import family.fisa.hangangpay.domain.transaction.service.payment.PaymentExecutionStateWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PaymentIntentExpirySchedulerTest {

    @Mock private PaymentExecutionStateWriter paymentExecutionStateWriter;

    @InjectMocks private PaymentIntentExpiryScheduler scheduler;

    @Test
    @DisplayName("TTL 지난 PENDING 결제 intent 만료를 트랜잭션이 있는 StateWriter에 위임한다")
    void expireStaleIntents_delegatesToStateWriter() {
        given(paymentExecutionStateWriter.expireStaleIntents(any(), any())).willReturn(2);

        scheduler.expireStaleIntents();

        verify(paymentExecutionStateWriter).expireStaleIntents(any(), any());
    }
}
