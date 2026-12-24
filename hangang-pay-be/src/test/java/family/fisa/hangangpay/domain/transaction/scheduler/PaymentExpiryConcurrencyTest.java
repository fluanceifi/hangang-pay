package family.fisa.hangangpay.domain.transaction.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

import family.fisa.hangangpay.client.bank.BankClient;
import family.fisa.hangangpay.client.bank.dto.PaymentRequest;
import family.fisa.hangangpay.client.bank.dto.PaymentResponse;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentExecuteRequest;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyDecision;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyStore;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.domain.transaction.service.TransactionCommandService;
import family.fisa.hangangpay.domain.transaction.service.payment.PaymentExecutionStateWriter;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 만료와 실행을 실제 MySQL에서 겹친다. H2와 MySQL은 기본 격리 수준이 달라 따로 확인한다. */
@Slf4j
@SpringBootTest
@ActiveProfiles({"test", "mysql-test"})
@Import(PaymentFixture.class)
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
class PaymentExpiryConcurrencyTest {

    private static final int ROUNDS = 1_000;
    private static final int TTL_MINUTES = 10;

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentExecutionStateWriter paymentExecutionStateWriter;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private PaymentLockManager paymentLockManager;
    @MockitoBean private PaymentIdempotencyStore paymentIdempotencyStore;
    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private BankClient bankClient;

    private final Set<String> sentToBank = ConcurrentHashMap.newKeySet();
    private volatile CountDownLatch statusChecked;

    @Test
    @DisplayName("만료와 실행을 1,000번 겹쳐도 은행에 나간 결제가 만료로 남거나, 만료된 결제가 실행되지 않는다")
    void expireAndExecute_neverBothWin() throws Exception {
        givenCollaborators();
        Payer payer = fixture.savePayer();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int executed = 0;
        int expired = 0;
        int mismatched = 0;

        for (int round = 0; round < ROUNDS; round++) {
            String uuid =
                    fixture.savePayment(
                            payer,
                            TransactionStatus.PENDING,
                            LocalDateTime.now().minusMinutes(TTL_MINUTES + 1));
            statusChecked = new CountDownLatch(1);

            Future<?> execution = pool.submit(() -> execute(payer, uuid));
            Future<Integer> expiry = pool.submit(this::expireAfterStatusCheck);
            execution.get();
            boolean closedByBatch = expiry.get() == 1;

            boolean sent = sentToBank.contains(uuid);
            executed += sent ? 1 : 0;
            expired += closedByBatch ? 1 : 0;
            boolean consistent =
                    closedByBatch
                            ? !sent && fixture.status(uuid) == TransactionStatus.EXPIRED
                            : sent;
            mismatched += consistent ? 0 : 1;
        }
        pool.shutdown();

        log.info("겹친 횟수={}, 실행={}, 만료={}, 어긋남={}", ROUNDS, executed, expired, mismatched);
        assertThat(mismatched).isZero();
        assertThat(executed + expired).isEqualTo(ROUNDS);
        // 한쪽만 계속 이겼다면 겹친 시험이 아니다
        assertThat(executed).isPositive();
        assertThat(expired).isPositive();
    }

    private void givenCollaborators() {
        given(paymentLockManager.withTransactionLock(any(), any()))
                .willAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        given(paymentIdempotencyStore.beginExecution(any(), any(), any()))
                .willReturn(PaymentIdempotencyDecision.newRequest());
        given(bankClient.payment(any()))
                .willAnswer(
                        invocation -> {
                            PaymentRequest request = invocation.getArgument(0);
                            sentToBank.add(request.transactionUuid());
                            return new PaymentResponse(
                                    request.transactionUuid(),
                                    "SUCCESS",
                                    LocalDateTime.now(),
                                    BigDecimal.ZERO,
                                    BigDecimal.ZERO);
                        });
        // 상태 확인은 끝났고 PROCESSING으로 바꾸기 직전인 순간에 만료 배치를 출발시킨다
        willAnswer(
                        invocation -> {
                            statusChecked.countDown();
                            LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(2_000_000));
                            return null;
                        })
                .given(paymentRateLimiter)
                .checkBankOutboundRateLimit();
    }

    private void execute(Payer payer, String uuid) {
        try {
            transactionCommandService.executePayment(
                    payer.userId(),
                    payer.partyId(),
                    uuid,
                    new PaymentExecuteRequest(PaymentFixture.PIN));
        } catch (BusinessException e) {
            log.debug("실행이 멈춤. transactionUuid={}, code={}", uuid, e.getCode());
        }
    }

    private int expireAfterStatusCheck() throws InterruptedException {
        statusChecked.await();
        LocalDateTime now = LocalDateTime.now();
        return paymentExecutionStateWriter.expireStaleIntents(now.minusMinutes(TTL_MINUTES), now);
    }
}
