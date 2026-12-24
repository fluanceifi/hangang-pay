package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

import family.fisa.hangangpay.client.bank.FakeBank;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentCancelRequest;
import family.fisa.hangangpay.domain.transaction.dto.response.PaymentCancelResponse;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.global.code.error.BaseErrorCode;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 가맹점이 같은 결제의 취소를 다시 요청했을 때의 답을 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Import(PaymentFixture.class)
class PaymentCancelIntegrationTest {

    private static final FakeBank bank = new FakeBank();

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private CancelLockManager cancelLockManager;

    private Payer payer;
    private String payment;

    @DynamicPropertySource
    static void bankUrl(DynamicPropertyRegistry registry) {
        registry.add("bank.base-url", bank::url);
    }

    @AfterAll
    static void stopBank() {
        bank.close();
    }

    @BeforeEach
    void setUp() {
        given(cancelLockManager.withCancelLock(any(), any()))
                .willAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        bank.willReply(FakeBank.success());
        payer = fixture.savePayer();
        payment =
                fixture.savePayment(
                        payer, TransactionStatus.SUCCESS, LocalDateTime.now().minusMinutes(1));
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    @Test
    @DisplayName("다시 취소: PIN을 틀린 뒤 맞게 넣으면 취소된다")
    void cancel_afterWrongPin_succeeds() {
        assertRefused(payer.merchantPartyId(), "000000", TransactionErrorCode.INVALID_PAYMENT_PIN);

        assertThat(cancel().status()).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("다시 취소: 다른 가맹점이 먼저 취소를 시도했어도 원래 가맹점은 취소할 수 있다")
    void cancel_afterOtherMerchantTried_succeeds() {
        Long otherMerchant = fixture.savePayer().merchantPartyId();
        assertRefused(
                otherMerchant, PaymentFixture.PIN, TransactionErrorCode.PAYMENT_CANCEL_FORBIDDEN);

        assertThat(cancel().status()).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("다시 취소: 은행이 거절한 뒤 다시 요청하면 취소된다")
    void cancel_afterRefusal_succeeds() {
        bank.willReply(FakeBank.error(400, "TRANSACTION_INSUFFICIENT_BALANCE"));
        assertRefused(
                payer.merchantPartyId(), PaymentFixture.PIN, TransactionErrorCode.CANCEL_FAILED);

        bank.willReply(FakeBank.success());
        assertThat(cancel().status()).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("다시 취소: 모르던 취소가 실패로 확정된 뒤 다시 요청하면 취소된다")
    void cancel_afterRecoveredAsFailed_succeeds() {
        bank.willReply(FakeBank.dropped());
        String unknown = cancel().transactionUuid();
        fixture.changeStatus(
                unknown, TransactionStatus.UNKNOWN, LocalDateTime.now().minusMinutes(6));
        bank.willReply(FakeBank.error(404, "TRANSACTION_NOT_FOUND"));
        transactionCommandService.recoverCancel(
                payer.merchantPartyId(), fixture.transactionId(payment));
        assertThat(fixture.status(unknown)).isEqualTo(TransactionStatus.FAILED);

        bank.willReply(FakeBank.success());
        assertThat(cancel().status()).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("다시 취소: 이미 취소된 결제는 은행을 부르지 않고 처음 결과를 돌려준다")
    void cancel_afterSuccess_returnsSameResult() {
        PaymentCancelResponse first = cancel();
        PaymentCancelResponse second = cancel();

        assertThat(second.transactionUuid()).isEqualTo(first.transactionUuid());
        assertThat(second.status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(second.approvalNumber()).isEqualTo(first.approvalNumber());
        assertThat(second.amount()).isEqualByComparingTo(first.amount());
        assertThat(second.confirmedAt()).isNotNull();
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 취소: 결과를 모르는 취소가 있으면 은행을 부르지 않고 모른다고 답한다")
    void cancel_whileUnknown_returnsUnknown() {
        String unknown =
                fixture.saveCancel(payment, TransactionStatus.UNKNOWN, LocalDateTime.now());

        PaymentCancelResponse response = cancel();

        assertThat(response.transactionUuid()).isEqualTo(unknown);
        assertThat(response.status()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("다시 취소: 처리 중인 취소가 있으면 은행을 부르지 않고 처리 중이라고 답한다")
    void cancel_whileProcessing_answersProcessing() {
        fixture.saveCancel(payment, TransactionStatus.PROCESSING, LocalDateTime.now());

        assertRefused(
                payer.merchantPartyId(),
                PaymentFixture.PIN,
                TransactionErrorCode.CANCEL_ALREADY_PROCESSING);
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("요청 제한: 한도를 넘으면 PIN이 맞는지 알려 주지 않는다")
    void cancel_overLimit_doesNotCheckPin() {
        AtomicInteger used = new AtomicInteger();
        willAnswer(
                        call -> {
                            if (used.incrementAndGet() > 20) {
                                throw new BusinessException(
                                        TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
                            }
                            return null;
                        })
                .given(paymentRateLimiter)
                .checkCancelRateLimit(payer.merchantPartyId());

        for (int i = 0; i < 20; i++) {
            assertRefused(
                    payer.merchantPartyId(), "000000", TransactionErrorCode.INVALID_PAYMENT_PIN);
        }

        assertRefused(
                payer.merchantPartyId(),
                "000000",
                TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
        assertRefused(
                payer.merchantPartyId(),
                PaymentFixture.PIN,
                TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
        assertThat(bank.received()).isEmpty();
    }

    private PaymentCancelResponse cancel() {
        return cancel(payer.merchantPartyId(), PaymentFixture.PIN);
    }

    private PaymentCancelResponse cancel(Long merchantPartyId, String pin) {
        return transactionCommandService.executeCancel(
                merchantPartyId, fixture.transactionId(payment), new PaymentCancelRequest(pin));
    }

    private void assertRefused(Long merchantPartyId, String pin, BaseErrorCode code) {
        assertThatThrownBy(() -> cancel(merchantPartyId, pin))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", code);
    }
}
