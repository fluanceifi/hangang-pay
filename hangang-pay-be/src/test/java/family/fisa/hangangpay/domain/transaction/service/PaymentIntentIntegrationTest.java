package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentIntentCreateRequest;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 결제하기를 다시 눌렀을 때 같은 결제를 돌려받는 경우와 새 결제가 만들어지는 경우를 실제 DB로 확인한다. */
@SpringBootTest
@ActiveProfiles("test")
@Import(PaymentFixture.class)
class PaymentIntentIntegrationTest {

    private static final long AMOUNT = 10_000;

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private PaymentRateLimiter paymentRateLimiter;

    private Payer payer;

    @BeforeEach
    void setUp() {
        payer = fixture.savePayer();
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    @ParameterizedTest
    @EnumSource(TransactionStatus.class)
    @DisplayName("같은 키를 다시 보내면 결제가 어떤 상태든 같은 번호를 돌려준다")
    void sameKey_returnsSamePayment(TransactionStatus status) {
        String key = newKey();
        String first = pressPay(payer, AMOUNT, key);
        fixture.changeStatus(first, status, LocalDateTime.now().minusMinutes(1));

        assertThat(pressPay(payer, AMOUNT, key)).isEqualTo(first);
        assertThat(fixture.countPayments(payer)).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 키로 금액을 바꿔 보내면 거절한다")
    void sameKey_differentAmount_throwsConflict() {
        String key = newKey();
        pressPay(payer, AMOUNT, key);

        assertConflict(() -> pressPay(payer, AMOUNT + 1, key));
    }

    @Test
    @DisplayName("같은 키로 가맹점을 바꿔 보내면 거절한다")
    void sameKey_differentMerchant_throwsConflict() {
        String key = newKey();
        pressPay(payer, AMOUNT, key);
        Long otherMerchant = fixture.savePayer().merchantPartyId();
        Payer sameUser = new Payer(payer.userId(), payer.partyId(), otherMerchant);

        assertConflict(() -> pressPay(sameUser, AMOUNT, key));
    }

    @Test
    @DisplayName("다른 사용자가 같은 키를 보내면 서로 다른 결제다")
    void sameKey_differentUser_createsSeparatePayments() {
        String key = newKey();

        assertThat(pressPay(fixture.savePayer(), AMOUNT, key))
                .isNotEqualTo(pressPay(payer, AMOUNT, key));
    }

    @ParameterizedTest
    @EnumSource(names = {"PENDING", "PROCESSING", "UNKNOWN"})
    @DisplayName("끝나지 않은 같은 결제가 10분 안에 있으면 새 키를 보내도 그 결제를 돌려준다")
    void newKey_whileUnfinished_returnsSamePayment(TransactionStatus status) {
        String unfinished = fixture.savePayment(payer, status, LocalDateTime.now().minusMinutes(9));

        assertThat(pressPay(payer, AMOUNT, newKey())).isEqualTo(unfinished);
        assertThat(fixture.countPayments(payer)).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(names = {"SUCCESS", "FAILED", "EXPIRED"})
    @DisplayName("끝난 결제 뒤에 새 키를 보내면 새 결제다")
    void newKey_afterFinished_createsPayment(TransactionStatus status) {
        String finished = fixture.savePayment(payer, status, LocalDateTime.now().minusMinutes(1));

        assertThat(pressPay(payer, AMOUNT, newKey())).isNotEqualTo(finished);
    }

    @Test
    @DisplayName("10분이 지난 결제는 이어서 쓰지 않는다")
    void newKey_afterTtl_createsPayment() {
        String stale =
                fixture.savePayment(
                        payer, TransactionStatus.PENDING, LocalDateTime.now().minusMinutes(11));

        assertThat(pressPay(payer, AMOUNT, newKey())).isNotEqualTo(stale);
    }

    private String pressPay(Payer payer, long amount, String key) {
        return transactionCommandService
                .createPaymentIntent(
                        payer.partyId(),
                        new PaymentIntentCreateRequest(
                                payer.merchantPartyId(), BigDecimal.valueOf(amount), null, key))
                .transactionUuid();
    }

    private void assertConflict(Runnable request) {
        assertThatThrownBy(request::run)
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", TransactionErrorCode.IDEMPOTENCY_CONFLICT);
        assertThat(fixture.countPayments(payer)).isEqualTo(1);
    }

    private String newKey() {
        return UUID.randomUUID().toString();
    }
}
