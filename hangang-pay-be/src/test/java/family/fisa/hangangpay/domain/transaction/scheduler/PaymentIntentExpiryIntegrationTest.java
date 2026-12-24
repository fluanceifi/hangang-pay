package family.fisa.hangangpay.domain.transaction.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.verifyNoInteractions;

import family.fisa.hangangpay.client.bank.BankClient;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentExecuteRequest;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyDecision;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyStore;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.domain.transaction.service.TransactionCommandService;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Supplier;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 만료 배치와 결제 실행을 실제 빈으로 호출한다.
 *
 * <p>클래스에 @Transactional을 붙이지 않는다. 시험이 트랜잭션을 대신 열어 주면 배치에 트랜잭션이 없어도 통과한다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(PaymentFixture.class)
class PaymentIntentExpiryIntegrationTest {

    @Autowired private PaymentIntentExpiryScheduler scheduler;
    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private LockProvider lockProvider;
    @MockitoBean private PaymentLockManager paymentLockManager;
    @MockitoBean private PaymentIdempotencyStore paymentIdempotencyStore;
    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private BankClient bankClient;

    private Payer payer;

    @BeforeEach
    void setUp() {
        given(lockProvider.lock(any())).willReturn(Optional.of(() -> {}));
        payer = fixture.savePayer();
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    @Test
    @DisplayName("10분 지난 PENDING 결제만 EXPIRED로 바뀐다")
    void expireStaleIntents_expiresOnlyStalePending() {
        String stale = savePending(11);
        String live = savePending(9);

        scheduler.expireStaleIntents();

        assertThat(fixture.status(stale)).isEqualTo(TransactionStatus.EXPIRED);
        assertThat(fixture.status(live)).isEqualTo(TransactionStatus.PENDING);
    }

    @Test
    @DisplayName("상태를 확인한 뒤 만료가 먼저 확정되면 은행을 부르지 않고, 만료 상태를 덮어쓰지 않는다")
    void executePayment_stopsWhenExpiredAfterStatusCheck() {
        String uuid = savePending(11);
        given(paymentLockManager.withTransactionLock(any(), any()))
                .willAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        given(paymentIdempotencyStore.beginExecution(any(), any(), any()))
                .willReturn(PaymentIdempotencyDecision.newRequest());
        // 상태 확인과 PROCESSING 저장 사이에 만료 배치가 끼어든다
        willAnswer(
                        invocation -> {
                            scheduler.expireStaleIntents();
                            return null;
                        })
                .given(paymentRateLimiter)
                .checkBankOutboundRateLimit();

        assertThatThrownBy(
                        () ->
                                transactionCommandService.executePayment(
                                        payer.userId(),
                                        payer.partyId(),
                                        uuid,
                                        new PaymentExecuteRequest(PaymentFixture.PIN)))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", TransactionErrorCode.INVALID_PAYMENT_STATUS);

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.EXPIRED);
        verifyNoInteractions(bankClient);
    }

    private String savePending(int minutesAgo) {
        return fixture.savePayment(
                payer, TransactionStatus.PENDING, LocalDateTime.now().minusMinutes(minutesAgo));
    }
}
