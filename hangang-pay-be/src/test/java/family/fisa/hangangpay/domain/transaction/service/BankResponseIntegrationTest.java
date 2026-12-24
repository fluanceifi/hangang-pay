package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import family.fisa.hangangpay.client.bank.FakeBank;
import family.fisa.hangangpay.client.bank.FakeBank.Reply;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentCancelRequest;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentExecuteRequest;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelIdempotencyDecision;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelIdempotencyStore;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyDecision;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyStore;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.domain.transaction.scheduler.UnknownPaymentRecoveryScheduler;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * 은행이 보낼 수 있는 응답을 실제 HTTP로 보내고, 결제와 취소가 어떤 상태로 남는지 확인한다.
 *
 * <p>BankClient를 가짜로 바꾸지 않는다. 가짜는 실제 클라이언트가 던지지 않는 예외도 던질 수 있어, 재시도가 동작하지 않아도 통과한다.
 */
@SpringBootTest(properties = "bank.payment.read-timeout=500ms")
@ActiveProfiles("test")
@Import(PaymentFixture.class)
@ExtendWith(OutputCaptureExtension.class)
class BankResponseIntegrationTest {

    private static final FakeBank bank = new FakeBank();

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private UnknownPaymentRecoveryScheduler scheduler;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private LockProvider lockProvider;
    @MockitoBean private PaymentLockManager paymentLockManager;
    @MockitoBean private PaymentIdempotencyStore paymentIdempotencyStore;
    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private CancelLockManager cancelLockManager;
    @MockitoBean private CancelIdempotencyStore cancelIdempotencyStore;

    private Payer payer;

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
        // 매분 도는 실제 스케줄러가 시험 도중에 끼어들지 않게, 시험이 직접 부를 때만 잠금을 내준다
        given(lockProvider.lock(any()))
                .willAnswer(
                        invocation ->
                                Thread.currentThread().getName().startsWith("scheduling-")
                                        ? Optional.empty()
                                        : Optional.of((SimpleLock) () -> {}));
        given(paymentLockManager.withTransactionLock(any(), any()))
                .willAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        given(paymentIdempotencyStore.beginExecution(any(), any(), any()))
                .willReturn(PaymentIdempotencyDecision.newRequest());
        given(cancelLockManager.withCancelLock(any(), any()))
                .willAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        given(cancelIdempotencyStore.beginCancel(any(), any()))
                .willReturn(CancelIdempotencyDecision.newRequest());
        payer = fixture.savePayer();
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    // ===== 결제와 취소 실행 =====

    static Stream<Reply> unknownReplies() {
        return Stream.of(
                FakeBank.error(500, "COMMON_INTERNAL_SERVER_ERROR"),
                FakeBank.error(502, "BLOCKCHAIN_RPC_FAILED"),
                FakeBank.error(409, "TRANSACTION_DUPLICATE_PROCESSING"),
                FakeBank.proxyError(503),
                FakeBank.proxyError(404),
                FakeBank.dropped(),
                FakeBank.cutOff(),
                bank.silent());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unknownReplies")
    @DisplayName("결제: 결과를 알 수 없는 응답이면 같은 번호로 한 번 더 보내고 UNKNOWN으로 남긴다")
    void executePayment_unknownReply_retriesOnceThenUnknown(Reply reply) {
        String uuid = savePayment(TransactionStatus.PENDING, 0);
        bank.willReply(reply);

        TransactionStatus status = executePayment(uuid);

        assertThat(status).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(bank.received()).hasSize(2).allMatch(request -> request.contains(uuid));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unknownReplies")
    @DisplayName("취소: 결과를 알 수 없는 응답이면 같은 번호로 한 번 더 보내고 UNKNOWN으로 남긴다")
    void executeCancel_unknownReply_retriesOnceThenUnknown(Reply reply) {
        String originalUuid = savePayment(TransactionStatus.SUCCESS, 0);
        bank.willReply(reply);

        TransactionStatus status = executeCancel(originalUuid);

        assertThat(status).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(fixture.cancelStatus(originalUuid)).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(bank.received()).hasSize(2);
        assertThat(bank.received().get(1)).isEqualTo(bank.received().get(0));
    }

    static Stream<Arguments> refusals() {
        return Stream.of(
                Arguments.of(
                        FakeBank.error(400, "TRANSACTION_INSUFFICIENT_BALANCE"),
                        TransactionErrorCode.PAYMENT_INSUFFICIENT_BALANCE),
                Arguments.of(
                        FakeBank.error(422, "TRANSACTION_ALREADY_FAILED"),
                        TransactionErrorCode.PAYMENT_ALREADY_FAILED),
                Arguments.of(
                        FakeBank.error(404, "BANK_WALLET_NOT_FOUND"),
                        TransactionErrorCode.PAYMENT_FAILED));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    @DisplayName("결제: 은행이 거절하면 다시 보내지 않고 FAILED로 확정한다")
    void executePayment_refused_failsWithoutRetry(Reply reply, TransactionErrorCode expected) {
        String uuid = savePayment(TransactionStatus.PENDING, 0);
        bank.willReply(reply);

        assertThatThrownBy(() -> executePayment(uuid))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", expected);

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.FAILED);
        assertThat(bank.received()).hasSize(1);
    }

    static Stream<Reply> repliesHidingSuccess() {
        return Stream.of(
                FakeBank.error(500, "COMMON_INTERNAL_SERVER_ERROR"),
                FakeBank.dropped(),
                FakeBank.cutOff(),
                bank.silent());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("repliesHidingSuccess")
    @DisplayName("결제: 첫 응답을 받지 못했어도 다시 보내 성공을 확인하면 SUCCESS로 확정한다")
    void executePayment_retrySucceeds(Reply first) {
        String uuid = savePayment(TransactionStatus.PENDING, 0);
        bank.willReply(first, FakeBank.success());

        assertThat(executePayment(uuid)).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(bank.received()).hasSize(2);
    }

    // ===== 복구 =====

    @Test
    @DisplayName("복구: 은행이 성공이라고 답하면 결제와 취소 모두 승인번호를 붙여 SUCCESS로 확정한다")
    void recover_successAtBank_assignsApprovalNumber() {
        String payment = savePayment(TransactionStatus.UNKNOWN, 1);
        String cancel =
                fixture.saveCancel(
                        savePayment(TransactionStatus.SUCCESS, 60),
                        TransactionStatus.UNKNOWN,
                        LocalDateTime.now().minusMinutes(1));
        bank.willReply(FakeBank.success());

        recoverPayments();
        recoverCancels();

        for (String uuid : List.of(payment, cancel)) {
            assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.SUCCESS);
            assertThat(fixture.approvalNumber(uuid))
                    .endsWith("-%08d".formatted(fixture.transactionId(uuid)));
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"UNKNOWN", "PROCESSING"})
    @DisplayName("결제 복구: 은행에 기록이 없고 5분이 지났으면 FAILED로 확정한다")
    void recoverPayment_missingAtBank_failsAfterFiveMinutes(TransactionStatus stuck) {
        String uuid = savePayment(stuck, 6);
        bank.willReply(FakeBank.error(404, "TRANSACTION_NOT_FOUND"));

        recoverPayments();

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.FAILED);
    }

    @Test
    @DisplayName("결제 복구: 은행에 기록이 없어도 5분이 지나지 않았으면 UNKNOWN으로 둔다")
    void recoverPayment_missingAtBank_waitsFiveMinutes() {
        String uuid = savePayment(TransactionStatus.UNKNOWN, 4);
        bank.willReply(FakeBank.error(404, "TRANSACTION_NOT_FOUND"));

        recoverPayments();

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.UNKNOWN);
    }

    @Test
    @DisplayName("결제 복구: 조회를 거듭해도 5분을 세는 기준 시각은 밀리지 않는다")
    void recoverPayment_lookupDoesNotPostponeDeadline() {
        String uuid = savePayment(TransactionStatus.UNKNOWN, 6);
        bank.willReply(FakeBank.proxyError(503), FakeBank.error(404, "TRANSACTION_NOT_FOUND"));

        recoverPayments();
        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.UNKNOWN);

        recoverPayments();
        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.FAILED);
    }

    @Test
    @DisplayName("결제 복구: 은행 코드가 없는 404는 '기록 없음'으로 보지 않는다")
    void recoverPayment_proxyNotFound_keepsUnknown() {
        String uuid = savePayment(TransactionStatus.UNKNOWN, 6);
        bank.willReply(FakeBank.proxyError(404));

        recoverPayments();

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.UNKNOWN);
    }

    @ParameterizedTest
    @EnumSource(names = {"UNKNOWN", "PROCESSING"})
    @DisplayName("결제 복구: 10번 조회해도 모르면 닫지 않고 알리며, 은행이 돌아오면 확정한다")
    void recoverPayment_unresolvedAfterTenLookups_alertsAndKeepsLooking(
            TransactionStatus stuck, CapturedOutput output) {
        String uuid = savePayment(stuck, 6);
        bank.willReply(FakeBank.proxyError(503));

        for (int i = 0; i < 12; i++) {
            recoverPayments();
        }

        assertThat(bank.received()).hasSize(12);
        assertThat(fixture.status(uuid)).isEqualTo(stuck);
        assertThat(output).containsOnlyOnce("[ALERT]");

        bank.willReply(FakeBank.success());
        recoverPayments();

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("결제 복구: 은행이 한 건에 답하지 않아도 다음 건을 이어서 처리한다")
    void recoverPayment_silentLookup_doesNotBlockNext() {
        String first = savePayment(TransactionStatus.UNKNOWN, 6);
        String second = savePayment(TransactionStatus.UNKNOWN, 6);
        bank.willReply(bank.silent(), FakeBank.success());

        recoverPayments();

        assertThat(fixture.status(first)).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(fixture.status(second)).isEqualTo(TransactionStatus.SUCCESS);
    }

    @Test
    @DisplayName("취소 복구: 은행에 기록이 없으면 5분까지 기다린 뒤 FAILED로 확정한다")
    void recoverCancel_missingAtBank_failsAfterFiveMinutes() {
        String waiting =
                fixture.saveCancel(
                        savePayment(TransactionStatus.SUCCESS, 60),
                        TransactionStatus.UNKNOWN,
                        LocalDateTime.now().minusMinutes(4));
        String overdue =
                fixture.saveCancel(
                        savePayment(TransactionStatus.SUCCESS, 60),
                        TransactionStatus.UNKNOWN,
                        LocalDateTime.now().minusMinutes(6));
        bank.willReply(FakeBank.error(404, "TRANSACTION_NOT_FOUND"));

        recoverCancels();

        assertThat(fixture.status(waiting)).isEqualTo(TransactionStatus.UNKNOWN);
        assertThat(fixture.status(overdue)).isEqualTo(TransactionStatus.FAILED);
    }

    @ParameterizedTest
    @EnumSource(names = {"UNKNOWN", "PROCESSING"})
    @DisplayName("취소 복구: 10번 조회해도 모르면 닫지 않고 알리며, 은행이 돌아오면 확정한다")
    void recoverCancel_unresolvedAfterTenLookups_alertsAndKeepsLooking(
            TransactionStatus stuck, CapturedOutput output) {
        String uuid =
                fixture.saveCancel(
                        savePayment(TransactionStatus.SUCCESS, 60),
                        stuck,
                        LocalDateTime.now().minusMinutes(6));
        bank.willReply(FakeBank.proxyError(503));

        for (int i = 0; i < 12; i++) {
            recoverCancels();
        }

        assertThat(bank.received()).hasSize(12);
        assertThat(fixture.status(uuid)).isEqualTo(stuck);
        assertThat(output).containsOnlyOnce("[ALERT]");

        bank.willReply(FakeBank.success());
        recoverCancels();

        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.SUCCESS);
    }

    // ===== 도우미 =====

    private String savePayment(TransactionStatus status, int minutesAgo) {
        return fixture.savePayment(payer, status, LocalDateTime.now().minusMinutes(minutesAgo));
    }

    private TransactionStatus executePayment(String uuid) {
        return withinTimeLimit(
                () ->
                        transactionCommandService
                                .executePayment(
                                        payer.userId(),
                                        payer.partyId(),
                                        uuid,
                                        new PaymentExecuteRequest(PaymentFixture.PIN))
                                .status());
    }

    private TransactionStatus executeCancel(String originalUuid) {
        return withinTimeLimit(
                () ->
                        transactionCommandService
                                .executeCancel(
                                        payer.merchantPartyId(),
                                        fixture.transactionId(originalUuid),
                                        new PaymentCancelRequest(PaymentFixture.PIN))
                                .status());
    }

    private void recoverPayments() {
        withinTimeLimit(
                () -> {
                    scheduler.resolveUnknownPayments();
                    return null;
                });
    }

    private void recoverCancels() {
        withinTimeLimit(
                () -> {
                    scheduler.resolveUnknownCancels();
                    return null;
                });
    }

    /** 제한 시간이 없으면 끝나지 않으므로 시험이 멈추지 않게 5초에서 끊는다. */
    private <T> T withinTimeLimit(Supplier<T> call) {
        return assertTimeoutPreemptively(Duration.ofSeconds(5), call::get);
    }
}
