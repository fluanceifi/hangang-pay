package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

import com.zaxxer.hikari.HikariDataSource;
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
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.sql.DataSource;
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

/** 10,000원 결제를 나눠 취소하거나, 같은 취소를 다시 요청했을 때의 답을 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Import(PaymentFixture.class)
class PaymentCancelIntegrationTest {

    private static final FakeBank bank = new FakeBank();
    private static final int FULL = 10_000;

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;
    @Autowired private DataSource dataSource;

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
        payment = savePayment();
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    // ===== 나눠서 취소 =====

    @Test
    @DisplayName("부분취소: 두 번 나눠 취소하면 남은 금액이 줄고, prev가 결제와 첫 취소를 차례로 가리킨다")
    void partialCancel_twice_reducesRemainingAndLinksPrev() {
        PaymentCancelResponse first = cancel(3_000, newKey());
        PaymentCancelResponse second = cancel(2_000, newKey());

        assertThat(first.amount()).isEqualByComparingTo("3000");
        assertThat(first.remainingAmount()).isEqualByComparingTo("7000");
        assertThat(second.amount()).isEqualByComparingTo("2000");
        assertThat(second.remainingAmount()).isEqualByComparingTo("5000");
        assertThat(fixture.prevTransactionUuid(first.transactionUuid())).isEqualTo(payment);
        assertThat(fixture.prevTransactionUuid(second.transactionUuid()))
                .isEqualTo(first.transactionUuid());
        assertThat(bank.received()).hasSize(2);
        assertThat(bank.received().get(0)).contains("\"amount\":3000").contains(payment);
        assertThat(bank.received().get(1)).contains("\"amount\":2000").contains(payment);
    }

    @Test
    @DisplayName("부분취소: 남은 금액보다 많으면 은행을 부르지 않고 거절하고, 다 취소한 뒤에는 이미 취소됐다고 답한다")
    void partialCancel_overRemaining_isRefused() {
        cancel(3_000, newKey());

        assertRefused(7_001, newKey(), TransactionErrorCode.CANCEL_AMOUNT_EXCEEDED);
        assertThat(cancel(7_000, newKey()).remainingAmount()).isEqualByComparingTo("0");
        assertRefused(1, newKey(), TransactionErrorCode.PAYMENT_ALREADY_CANCELLED);
        assertThat(bank.received()).hasSize(2);
    }

    @Test
    @DisplayName("부분취소: 실패한 취소는 지우지 않고, 다음 취소의 prev는 마지막으로 성공한 취소다")
    void partialCancel_afterFailure_linksToLastSuccess() {
        String succeeded = cancel(3_000, newKey()).transactionUuid();
        String failed = saveUnknownCancel(2_000, newKey());
        settle(failed, FakeBank.error(404, "TRANSACTION_NOT_FOUND"));

        PaymentCancelResponse next = cancel(1_000, newKey());

        assertThat(fixture.status(failed)).isEqualTo(TransactionStatus.FAILED);
        assertThat(fixture.prevTransactionUuid(failed)).isEqualTo(succeeded);
        assertThat(fixture.prevTransactionUuid(next.transactionUuid())).isEqualTo(succeeded);
        assertThat(next.remainingAmount()).isEqualByComparingTo("6000");
    }

    @Test
    @DisplayName("부분취소: 결과를 모르는 취소가 있으면 다음 취소를 받지 않고, 성공으로 확정되면 그만큼 뺀 금액까지만 받는다")
    void partialCancel_afterUnknownSucceeds_subtractsIt() {
        String unknown = saveUnknownCancel(3_000, newKey());
        assertRefused(1_000, newKey(), TransactionErrorCode.CANCEL_ALREADY_PROCESSING);

        PaymentCancelResponse settled = settle(unknown, FakeBank.success());

        assertThat(settled.status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(settled.remainingAmount()).isEqualByComparingTo("7000");
        assertRefused(7_001, newKey(), TransactionErrorCode.CANCEL_AMOUNT_EXCEEDED);
        assertThat(cancel(7_000, newKey()).remainingAmount()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("부분취소: 모르던 취소가 실패로 확정되면 그 금액을 다시 취소할 수 있다")
    void partialCancel_afterUnknownFails_restoresRemaining() {
        String unknown = saveUnknownCancel(3_000, newKey());

        PaymentCancelResponse settled =
                settle(unknown, FakeBank.error(404, "TRANSACTION_NOT_FOUND"));

        assertThat(settled.status()).isEqualTo(TransactionStatus.FAILED);
        assertThat(settled.remainingAmount()).isEqualByComparingTo("10000");
        assertThat(cancel(FULL, newKey()).remainingAmount()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("부분취소: 은행이 금액을 넘었다고 거절하면 그 이유를 그대로 알려 준다")
    void partialCancel_refusedByBankForAmount_keepsReason() {
        bank.willReply(FakeBank.error(400, "CANCEL_AMOUNT_EXCEEDED"));

        assertRefused(3_000, newKey(), TransactionErrorCode.CANCEL_AMOUNT_EXCEEDED);
    }

    // ===== 다시 취소 =====

    @Test
    @DisplayName("다시 취소: PIN을 틀린 뒤 맞게 넣으면 취소된다")
    void cancel_afterWrongPin_succeeds() {
        String key = newKey();
        assertRefused(
                payer.merchantPartyId(),
                new PaymentCancelRequest("000000", new BigDecimal(FULL), key),
                TransactionErrorCode.INVALID_PAYMENT_PIN);

        assertThat(cancel(FULL, key).status()).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("다시 취소: 다른 가맹점이 먼저 취소를 시도했어도 원래 가맹점은 취소할 수 있다")
    void cancel_afterOtherMerchantTried_succeeds() {
        assertRefused(
                fixture.savePayer().merchantPartyId(),
                request(FULL, newKey()),
                TransactionErrorCode.PAYMENT_CANCEL_FORBIDDEN);

        assertThat(cancel(FULL, newKey()).status()).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("다시 취소: 은행이 거절한 뒤 새로 요청하면 취소되고, 같은 요청을 다시 보내면 이미 실패했다고 답한다")
    void cancel_afterRefusal_needsNewRequest() {
        String key = newKey();
        bank.willReply(FakeBank.error(400, "TRANSACTION_INSUFFICIENT_BALANCE"));
        assertRefused(FULL, key, TransactionErrorCode.CANCEL_FAILED);

        bank.willReply(FakeBank.success());
        assertRefused(FULL, key, TransactionErrorCode.CANCEL_ALREADY_FAILED);
        assertThat(cancel(FULL, newKey()).status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 취소: 끝난 취소와 같은 요청이면 은행을 부르지 않고 처음 결과를 돌려준다")
    void cancel_sameRequestAfterSuccess_returnsSameResult() {
        String key = newKey();
        PaymentCancelResponse first = cancel(3_000, key);
        PaymentCancelResponse second = cancel(3_000, key);

        assertThat(second.transactionUuid()).isEqualTo(first.transactionUuid());
        assertThat(second.status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(second.approvalNumber()).isEqualTo(first.approvalNumber());
        assertThat(second.amount()).isEqualByComparingTo("3000");
        assertThat(second.remainingAmount()).isEqualByComparingTo("7000");
        assertThat(second.confirmedAt()).isNotNull();
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 취소: 결과를 모르는 취소와 같은 요청이면 은행을 부르지 않고 모른다고 답한다")
    void cancel_sameRequestWhileUnknown_returnsUnknown() {
        String key = newKey();
        String unknown = saveUnknownCancel(3_000, key);

        PaymentCancelResponse response = cancel(3_000, key);

        assertThat(response.transactionUuid()).isEqualTo(unknown);
        assertThat(response.status()).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(response.confirmedAt()).isNull();
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("다시 취소: 처리 중인 취소가 있으면 은행을 부르지 않고 처리 중이라고 답한다")
    void cancel_whileProcessing_answersProcessing() {
        String key = newKey();
        fixture.changeStatus(
                saveUnknownCancel(3_000, key), TransactionStatus.PROCESSING, LocalDateTime.now());

        assertRefused(3_000, key, TransactionErrorCode.CANCEL_ALREADY_PROCESSING);
        assertRefused(3_000, newKey(), TransactionErrorCode.CANCEL_ALREADY_PROCESSING);
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("다시 취소: 같은 키로 금액이나 결제가 다른 요청이 오면 거절한다")
    void cancel_sameKeyDifferentContent_isRejected() {
        String key = newKey();
        cancel(3_000, key);

        assertRefused(4_000, key, TransactionErrorCode.IDEMPOTENCY_CONFLICT);
        payment = savePayment();
        assertRefused(3_000, key, TransactionErrorCode.IDEMPOTENCY_CONFLICT);
        assertThat(bank.received()).hasSize(1);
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
        PaymentCancelRequest wrongPin =
                new PaymentCancelRequest("000000", new BigDecimal(FULL), newKey());

        for (int i = 0; i < 20; i++) {
            assertRefused(
                    payer.merchantPartyId(), wrongPin, TransactionErrorCode.INVALID_PAYMENT_PIN);
        }

        assertRefused(
                payer.merchantPartyId(),
                wrongPin,
                TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
        assertRefused(FULL, newKey(), TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
        assertThat(bank.received()).isEmpty();
    }

    // ===== 다시 확인 =====

    @Test
    @DisplayName("다시 확인: 스케줄러가 먼저 확정한 취소는 은행을 부르지 않고 그 결과를 돌려준다")
    void recover_afterSettled_returnsResult() {
        String key = newKey();
        settle(saveUnknownCancel(3_000, key), FakeBank.success());
        bank.willReply(FakeBank.success());

        PaymentCancelResponse response = recover(payer.merchantPartyId(), key);

        assertThat(response.status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(response.amount()).isEqualByComparingTo("3000");
        assertThat(response.remainingAmount()).isEqualByComparingTo("7000");
        assertThat(response.confirmedAt()).isNotNull();
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("다시 확인: 결과를 모르는 취소는 은행에 물어 확정한다")
    void recover_whileUnknown_asksBank() {
        String key = newKey();
        saveUnknownCancel(3_000, key);

        assertThat(recover(payer.merchantPartyId(), key).status())
                .isEqualTo(TransactionStatus.SUCCESS);
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 확인: 접수된 적 없거나, 다른 가맹점이거나, 다른 결제의 취소면 찾을 수 없다고 답한다")
    void recover_notFound() {
        String key = newKey();
        cancel(3_000, key);

        assertNotFound(payer.merchantPartyId(), newKey());
        assertNotFound(fixture.savePayer().merchantPartyId(), key);
        payment = savePayment();
        assertNotFound(payer.merchantPartyId(), key);
    }

    // ===== 여러 결제를 한꺼번에 =====

    @Test
    @DisplayName("동시 취소: 커넥션 수만큼 한꺼번에 취소해도 커넥션이 모자라 멈추지 않는다")
    void cancel_asManyAsConnections_allFinish() throws Exception {
        List<Callable<PaymentCancelResponse>> cancels = new ArrayList<>();
        for (int i = 0; i < connections(); i++) {
            Long paymentId = fixture.transactionId(savePayment());
            cancels.add(
                    () ->
                            transactionCommandService.executeCancel(
                                    payer.merchantPartyId(), paymentId, request(3_000, newKey())));
        }

        assertThat(runAtOnce(cancels)).containsOnly(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("동시 취소: 커넥션 수만큼 한꺼번에 다시 확인해도 커넥션이 모자라 멈추지 않는다")
    void recover_asManyAsConnections_allFinish() throws Exception {
        List<Callable<PaymentCancelResponse>> recoveries = new ArrayList<>();
        for (int i = 0; i < connections(); i++) {
            String key = newKey();
            payment = savePayment();
            saveUnknownCancel(3_000, key);
            Long paymentId = fixture.transactionId(payment);
            recoveries.add(
                    () ->
                            transactionCommandService.recoverCancel(
                                    payer.merchantPartyId(), paymentId, key));
        }

        assertThat(runAtOnce(recoveries)).containsOnly(TransactionStatus.SUCCESS);
    }

    private int connections() throws SQLException {
        return dataSource.unwrap(HikariDataSource.class).getMaximumPoolSize();
    }

    /** 모두 락 앞에 모일 때까지 기다렸다가 함께 지나가게 한다. */
    private List<TransactionStatus> runAtOnce(List<Callable<PaymentCancelResponse>> requests)
            throws Exception {
        CyclicBarrier gate = new CyclicBarrier(requests.size());
        willAnswer(
                        call -> {
                            gate.await(10, TimeUnit.SECONDS);
                            return call.<Supplier<?>>getArgument(1).get();
                        })
                .given(cancelLockManager)
                .withCancelLock(any(), any());

        ExecutorService pool = Executors.newFixedThreadPool(requests.size());
        try {
            List<TransactionStatus> statuses = new ArrayList<>();
            for (Future<PaymentCancelResponse> result : pool.invokeAll(requests)) {
                statuses.add(result.get().status());
            }
            return statuses;
        } finally {
            pool.shutdown();
        }
    }

    private String savePayment() {
        return fixture.savePayment(
                payer, TransactionStatus.SUCCESS, LocalDateTime.now().minusMinutes(1));
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static PaymentCancelRequest request(int amount, String key) {
        return new PaymentCancelRequest(PaymentFixture.PIN, new BigDecimal(amount), key);
    }

    private PaymentCancelResponse cancel(int amount, String key) {
        return cancel(payer.merchantPartyId(), request(amount, key));
    }

    private PaymentCancelResponse cancel(Long merchantPartyId, PaymentCancelRequest request) {
        return transactionCommandService.executeCancel(
                merchantPartyId, fixture.transactionId(payment), request);
    }

    private PaymentCancelResponse recover(Long merchantPartyId, String key) {
        return transactionCommandService.recoverCancel(
                merchantPartyId, fixture.transactionId(payment), key);
    }

    /** 은행이 답하지 않아 결과를 모르는 취소를 만든다. 그 뒤 은행은 다시 성공으로 답한다. */
    private String saveUnknownCancel(int amount, String key) {
        bank.willReply(FakeBank.dropped());
        PaymentCancelResponse response = cancel(amount, key);
        assertThat(response.status()).isEqualTo(TransactionStatus.UNKNOWN);
        bank.willReply(FakeBank.success());
        return response.transactionUuid();
    }

    /** 결과를 모르게 된 지 5분이 지난 뒤, 은행이 reply로 답할 때 스케줄러가 하는 확인을 그대로 한다. */
    private PaymentCancelResponse settle(String cancelUuid, FakeBank.Reply reply) {
        fixture.changeStatus(
                cancelUuid, TransactionStatus.UNKNOWN, LocalDateTime.now().minusMinutes(6));
        bank.willReply(reply);
        PaymentCancelResponse response =
                transactionCommandService.recoverCancel(payment, cancelUuid);
        bank.willReply(FakeBank.success());
        return response;
    }

    private void assertRefused(int amount, String key, BaseErrorCode code) {
        assertRefused(payer.merchantPartyId(), request(amount, key), code);
    }

    private void assertRefused(
            Long merchantPartyId, PaymentCancelRequest request, BaseErrorCode code) {
        assertThatThrownBy(() -> cancel(merchantPartyId, request))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", code);
    }

    private void assertNotFound(Long merchantPartyId, String key) {
        assertThatThrownBy(() -> recover(merchantPartyId, key))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", TransactionErrorCode.CANCEL_NOT_FOUND);
    }
}
