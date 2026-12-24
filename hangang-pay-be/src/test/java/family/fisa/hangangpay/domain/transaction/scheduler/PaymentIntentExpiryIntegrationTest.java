package family.fisa.hangangpay.domain.transaction.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.verifyNoInteractions;

import family.fisa.hangangpay.client.bank.BankClient;
import family.fisa.hangangpay.domain.institution.entity.Institution;
import family.fisa.hangangpay.domain.party.entity.Party;
import family.fisa.hangangpay.domain.party.entity.PartyType;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentExecuteRequest;
import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyDecision;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyStore;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.domain.transaction.repository.TransactionRepository;
import family.fisa.hangangpay.domain.transaction.service.TransactionCommandService;
import family.fisa.hangangpay.domain.user.entity.User;
import family.fisa.hangangpay.domain.wallet.entity.Wallet;
import family.fisa.hangangpay.global.exception.BusinessException;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 만료 배치와 결제 실행을 실제 빈으로 호출한다.
 *
 * <p>클래스에 @Transactional을 붙이지 않는다. 시험이 트랜잭션을 대신 열어 주면 배치에 트랜잭션이 없어도 통과한다.
 */
@SpringBootTest
@ActiveProfiles("test")
class PaymentIntentExpiryIntegrationTest {

    private static final String PIN = "123456";

    @Autowired private PaymentIntentExpiryScheduler scheduler;
    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private TransactionRepository transactionRepository;
    @Autowired private EntityManager entityManager;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PasswordEncoder passwordEncoder;

    @MockitoBean private LockProvider lockProvider;
    @MockitoBean private PaymentLockManager paymentLockManager;
    @MockitoBean private PaymentIdempotencyStore paymentIdempotencyStore;
    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private BankClient bankClient;

    @BeforeEach
    void setUp() {
        given(lockProvider.lock(any())).willReturn(Optional.of(() -> {}));
    }

    @AfterEach
    void tearDown() {
        for (String table :
                new String[] {"transaction", "wallet", "users", "institution", "party"}) {
            jdbcTemplate.update("DELETE FROM " + table);
        }
    }

    @Test
    @DisplayName("10분 지난 PENDING 결제만 EXPIRED로 바뀐다")
    void expireStaleIntents_expiresOnlyStalePending() {
        String stale = savePendingPayment(null, null, LocalDateTime.now().minusMinutes(11));
        String live = savePendingPayment(null, null, LocalDateTime.now().minusMinutes(9));

        scheduler.expireStaleIntents();

        assertThat(status(stale)).isEqualTo(TransactionStatus.EXPIRED);
        assertThat(status(live)).isEqualTo(TransactionStatus.PENDING);
    }

    @Test
    @DisplayName("상태를 확인한 뒤 만료가 먼저 확정되면 은행을 부르지 않고, 만료 상태를 덮어쓰지 않는다")
    void executePayment_stopsWhenExpiredAfterStatusCheck() {
        User user = saveUser("user", PartyType.USER);
        User merchant = saveUser("merchant", PartyType.MERCHANT);
        String uuid =
                savePendingPayment(
                        user.getParty(), merchant.getParty(), LocalDateTime.now().minusMinutes(11));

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
                                        user.getId(),
                                        user.getParty().getId(),
                                        uuid,
                                        new PaymentExecuteRequest(PIN)))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("code", TransactionErrorCode.INVALID_PAYMENT_STATUS);

        assertThat(status(uuid)).isEqualTo(TransactionStatus.EXPIRED);
        verifyNoInteractions(bankClient);
    }

    private User saveUser(String name, PartyType partyType) {
        return transactionTemplate.execute(
                status -> {
                    Institution institution = entityManager.find(Institution.class, 1L);
                    if (institution == null) {
                        institution =
                                Institution.builder()
                                        .id(1L)
                                        .institutionCode("020")
                                        .institutionName("우리은행")
                                        .build();
                        entityManager.persist(institution);
                    }
                    Party party = Party.of(partyType);
                    entityManager.persist(party);
                    entityManager.persist(
                            Wallet.builder()
                                    .party(party)
                                    .institution(institution)
                                    .address("0x-" + name)
                                    .build());
                    User user =
                            User.builder()
                                    .party(party)
                                    .username(name)
                                    .passwordHash("password-hash")
                                    .paymentPinHash(passwordEncoder.encode(PIN))
                                    .phoneNumber(name)
                                    .build();
                    entityManager.persist(user);
                    return user;
                });
    }

    private String savePendingPayment(Party from, Party to, LocalDateTime createdAt) {
        String uuid = UUID.randomUUID().toString();
        transactionRepository.save(
                Transaction.forPayment(
                        uuid,
                        from,
                        to,
                        wallet(from),
                        wallet(to),
                        new BigDecimal("10000"),
                        null,
                        "아메리카노"));
        jdbcTemplate.update(
                "UPDATE transaction SET created_at = ? WHERE transaction_uuid = ?",
                createdAt,
                uuid);
        return uuid;
    }

    private Wallet wallet(Party party) {
        if (party == null) {
            return null;
        }
        return entityManager
                .createQuery("SELECT w FROM Wallet w WHERE w.party = :party", Wallet.class)
                .setParameter("party", party)
                .getSingleResult();
    }

    private TransactionStatus status(String uuid) {
        return transactionRepository.findByTransactionUuid(uuid).orElseThrow().getStatus();
    }
}
