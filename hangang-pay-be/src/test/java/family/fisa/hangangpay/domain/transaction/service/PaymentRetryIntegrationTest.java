package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

import family.fisa.hangangpay.client.bank.FakeBank;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentExecuteRequest;
import family.fisa.hangangpay.domain.transaction.dto.response.PaymentExecutionResponse;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.domain.user.code.error.UserErrorCode;
import family.fisa.hangangpay.global.code.error.BaseErrorCode;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 같은 번호로 실행이나 확인을 다시 요청했을 때의 답을 확인한다. Redis 코드는 그대로 쓰고 저장되는 곳만 메모리로 바꾼다. */
@SpringBootTest
@ActiveProfiles("test")
@Import(PaymentFixture.class)
class PaymentRetryIntegrationTest {

    private static final FakeBank bank = new FakeBank();

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private StringRedisTemplate redisTemplate;

    private final Map<String, String> redis = new ConcurrentHashMap<>();
    private ValueOperations<String, String> redisValues;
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
    @SuppressWarnings("unchecked")
    void setUp() {
        redisValues = mock(ValueOperations.class);
        given(redisTemplate.opsForValue()).willReturn(redisValues);
        given(redisValues.setIfAbsent(any(), any(), any(Duration.class)))
                .willAnswer(
                        call ->
                                redis.putIfAbsent(call.getArgument(0), call.getArgument(1))
                                        == null);
        given(redisValues.get(any())).willAnswer(call -> redis.get(call.<String>getArgument(0)));
        willAnswer(call -> redis.put(call.getArgument(0), call.getArgument(1)))
                .given(redisValues)
                .set(any(), any(), any(Duration.class));
        // 이 시험에서 Redis 스크립트를 쓰는 곳은 잠금 해제뿐이다
        given(redisTemplate.execute(any(RedisScript.class), any(List.class), any(Object[].class)))
                .willAnswer(call -> redis.remove(call.<List<String>>getArgument(1).get(0)) != null);
        bank.willReply(FakeBank.success());
        payer = fixture.savePayer();
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    // ===== 다시 실행 =====

    @Test
    @DisplayName("다시 실행: 요청 제한에 걸렸던 결제는 결제된다")
    void execute_afterRateLimit_succeeds() {
        String uuid = savePayment(TransactionStatus.PENDING);
        willThrow(new BusinessException(TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED))
                .willDoNothing()
                .given(paymentRateLimiter)
                .checkBankOutboundRateLimit();

        assertRefused(uuid, TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);

        assertThat(execute(uuid).status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 실행: PIN을 한도만큼 틀리면 그다음에는 PIN이 맞는지 알려 주지 않는다")
    void execute_afterWrongPins_doesNotCheckPin() {
        String uuid = savePayment(TransactionStatus.PENDING);
        AtomicInteger used = new AtomicInteger();
        willAnswer(
                        call -> {
                            if (used.incrementAndGet() > 5) {
                                throw new BusinessException(
                                        TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
                            }
                            return null;
                        })
                .given(paymentRateLimiter)
                .checkExecutionRateLimit(any(), any());

        for (int i = 0; i < 5; i++) {
            assertRefused(uuid, "000000", UserErrorCode.INVALID_PIN_NUMBER);
        }

        assertRefused(uuid, "000000", TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
        assertRefused(uuid, PaymentFixture.PIN, TransactionErrorCode.PAYMENT_RATE_LIMIT_EXCEEDED);
        assertThat(fixture.status(uuid)).isEqualTo(TransactionStatus.PENDING);
    }

    @Test
    @DisplayName("다시 실행: 끝난 결제는 은행을 부르지 않고 처음과 같은 응답을 돌려준다")
    void execute_afterSuccess_returnsSameResponse() {
        String uuid = savePayment(TransactionStatus.PENDING);

        assertThat(execute(uuid)).isEqualTo(execute(uuid));
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 실행: 성공한 뒤 응답을 저장하지 못했어도 은행을 부르지 않고 성공을 돌려준다")
    void execute_afterLostResponse_returnsSettledResult() {
        String uuid = savePayment(TransactionStatus.PENDING);
        willThrow(new RedisConnectionFailureException("Redis 연결 끊김"))
                .given(redisValues)
                .set(any(), any(), any(Duration.class));

        assertThatThrownBy(() -> execute(uuid)).isInstanceOf(RedisConnectionFailureException.class);

        PaymentExecutionResponse retried = execute(uuid);
        assertThat(retried.status()).isEqualTo(TransactionStatus.SUCCESS);
        assertThat(retried.approvalNumber()).isEqualTo(fixture.approvalNumber(uuid));
        assertThat(retried.merchantName()).isEqualTo("성수 한강카페");
        assertThat(retried.confirmedAt()).isNotNull();
        assertThat(bank.received()).hasSize(1);
    }

    @Test
    @DisplayName("다시 실행: 은행이 거절한 결제는 이미 실패했다고 답한다")
    void execute_afterRefusal_answersAlreadyFailed() {
        String uuid = savePayment(TransactionStatus.PENDING);
        bank.willReply(FakeBank.error(400, "TRANSACTION_INSUFFICIENT_BALANCE"));

        assertRefused(uuid, TransactionErrorCode.PAYMENT_INSUFFICIENT_BALANCE);
        assertRefused(uuid, TransactionErrorCode.PAYMENT_ALREADY_FAILED);
        assertThat(bank.received()).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(names = {"PROCESSING", "UNKNOWN"})
    @DisplayName("다시 실행: 아직 결과가 없는 결제는 은행을 부르지 않고 처리 중이라고 답한다")
    void execute_whileUnfinished_answersProcessing(TransactionStatus status) {
        String uuid = savePayment(status);

        assertRefused(uuid, TransactionErrorCode.PAYMENT_ALREADY_PROCESSING);
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("다시 실행: 만료된 결제는 만료됐다고 답한다")
    void execute_afterExpiry_answersExpired() {
        String uuid = savePayment(TransactionStatus.EXPIRED);

        assertRefused(uuid, TransactionErrorCode.PAYMENT_INTENT_EXPIRED);
        assertRefused(uuid, TransactionErrorCode.PAYMENT_INTENT_EXPIRED);
    }

    // ===== 다시 확인 =====

    @ParameterizedTest
    @EnumSource(names = {"SUCCESS", "FAILED"})
    @DisplayName("다시 확인: 이미 확정된 결제는 은행을 부르지 않고 그 결과를 돌려준다")
    void recover_afterSettled_returnsResult(TransactionStatus settled) {
        String uuid = savePayment(settled);

        PaymentExecutionResponse response =
                transactionCommandService.recoverPayment(payer.partyId(), uuid);

        assertThat(response.status()).isEqualTo(settled);
        assertThat(bank.received()).isEmpty();
    }

    @Test
    @DisplayName("다시 확인: 다른 사용자의 결제 결과는 돌려주지 않는다")
    void recover_otherUsersPayment_isRejected() {
        String uuid = savePayment(TransactionStatus.SUCCESS);
        Long otherParty = fixture.savePayer().partyId();

        assertThatThrownBy(() -> transactionCommandService.recoverPayment(otherParty, uuid))
                .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @EnumSource(names = {"PENDING", "EXPIRED"})
    @DisplayName("다시 확인: 은행에 보낸 적이 없는 결제는 복구 대상이 아니라고 답한다")
    void recover_neverSent_isRejected(TransactionStatus status) {
        String uuid = savePayment(status);

        assertThatThrownBy(() -> transactionCommandService.recoverPayment(payer.partyId(), uuid))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", TransactionErrorCode.PAYMENT_NOT_RECOVERABLE);
    }

    private String savePayment(TransactionStatus status) {
        return fixture.savePayment(payer, status, LocalDateTime.now().minusMinutes(1));
    }

    private PaymentExecutionResponse execute(String uuid) {
        return execute(uuid, PaymentFixture.PIN);
    }

    private PaymentExecutionResponse execute(String uuid, String pin) {
        return transactionCommandService.executePayment(
                payer.userId(), payer.partyId(), uuid, new PaymentExecuteRequest(pin));
    }

    private void assertRefused(String uuid, TransactionErrorCode code) {
        assertRefused(uuid, PaymentFixture.PIN, code);
    }

    private void assertRefused(String uuid, String pin, BaseErrorCode code) {
        assertThatThrownBy(() -> execute(uuid, pin))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", code);
    }
}
