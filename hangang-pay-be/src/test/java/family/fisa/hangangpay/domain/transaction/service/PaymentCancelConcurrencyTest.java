package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import family.fisa.hangangpay.client.bank.BankClient;
import family.fisa.hangangpay.client.bank.dto.CancelRequest;
import family.fisa.hangangpay.client.bank.dto.CancelResponse;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Cancelled;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentCancelRequest;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 같은 결제의 취소가 동시에 오는 상황을 실제 MySQL에서 만든다. Redis는 항상 통과시켜 DB만으로 막히는지 본다. */
@Slf4j
@SpringBootTest
@ActiveProfiles({"test", "mysql-test"})
@Import(PaymentFixture.class)
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
@Timeout(120)
class PaymentCancelConcurrencyTest {

    private static final int ROUNDS = 100;
    private static final int REQUESTS = 10;

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private CancelLockManager cancelLockManager;
    @MockitoBean private BankClient bankClient;

    private final AtomicInteger bankCalls = new AtomicInteger();

    @BeforeEach
    void setUp() {
        given(cancelLockManager.withCancelLock(any(), any()))
                .willAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
        given(bankClient.cancel(any()))
                .willAnswer(
                        invocation -> {
                            CancelRequest request = invocation.getArgument(0);
                            bankCalls.incrementAndGet();
                            return new CancelResponse(
                                    request.transactionUuid(),
                                    request.originalTransactionUuid(),
                                    "SUCCESS",
                                    LocalDateTime.now(),
                                    BigDecimal.ZERO,
                                    BigDecimal.ZERO);
                        });
    }

    @Test
    @DisplayName("같은 결제의 전액 취소 10건이 동시에 와도 은행은 1번만 부른다")
    void cancel_simultaneously_callsBankOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);

        for (int round = 0; round < ROUNDS; round++) {
            Payer payer = fixture.savePayer();
            String payment = savePayment(payer);
            simultaneously(pool, () -> cancel(payer, payment, "10000"));
        }
        pool.shutdown();

        log.info("같은 결제의 취소 {}번, 한 번에 {}건: 은행 호출={}", ROUNDS, REQUESTS, bankCalls.get());
        assertThat(bankCalls).hasValue(ROUNDS);
    }

    @Test
    @DisplayName("10,000원 결제에 3,000원 취소 10건이 동시에 와도 3건만 성공하고, prev가 한 줄로 이어진다")
    void partialCancel_simultaneously_neverExceedsPayment() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        int exceeded = 0;
        int branched = 0;
        BigDecimal largest = BigDecimal.ZERO;

        for (int round = 0; round < ROUNDS; round++) {
            Payer payer = fixture.savePayer();
            String payment = savePayment(payer);
            simultaneously(pool, () -> cancel(payer, payment, "3000"));

            List<Cancelled> cancels = fixture.successCancels(payment);
            BigDecimal sum =
                    cancels.stream()
                            .map(Cancelled::amount)
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
            largest = largest.max(sum);
            if (sum.compareTo(new BigDecimal("10000")) > 0) {
                exceeded++;
            }
            if (!isOneLine(payment, cancels)) {
                branched++;
            }
        }
        pool.shutdown();

        log.info(
                "부분취소 {}회차, 한 번에 {}건: 결제 금액 초과={}, prev가 갈라짐={}, 가장 많이 취소된 금액={}",
                ROUNDS,
                REQUESTS,
                exceeded,
                branched,
                largest);
        assertThat(exceeded).isZero();
        assertThat(branched).isZero();
        assertThat(bankCalls).hasValue(ROUNDS * 3);
    }

    /** 첫 취소는 결제를, 그다음부터는 바로 앞에 성공한 취소를 가리키는지 */
    private static boolean isOneLine(String payment, List<Cancelled> cancels) {
        String prev = payment;
        for (Cancelled cancel : cancels) {
            if (!prev.equals(cancel.prevTransactionUuid())) {
                return false;
            }
            prev = cancel.transactionUuid();
        }
        return true;
    }

    private String savePayment(Payer payer) {
        return fixture.savePayment(payer, TransactionStatus.SUCCESS, LocalDateTime.now());
    }

    /** 처리 중인 취소가 있다고 답하면 끝날 때까지 다시 보낸다. */
    private boolean cancel(Payer payer, String payment, String amount) {
        PaymentCancelRequest request =
                new PaymentCancelRequest(
                        PaymentFixture.PIN, new BigDecimal(amount), UUID.randomUUID().toString());
        while (true) {
            try {
                transactionCommandService.executeCancel(
                        payer.merchantPartyId(), fixture.transactionId(payment), request);
                return true;
            } catch (BusinessException e) {
                if (e.getCode() != TransactionErrorCode.CANCEL_ALREADY_PROCESSING) {
                    return false;
                }
            }
        }
    }

    private <T> List<T> simultaneously(ExecutorService pool, Callable<T> request) throws Exception {
        CyclicBarrier start = new CyclicBarrier(REQUESTS);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            futures.add(
                    pool.submit(
                            () -> {
                                start.await();
                                return request.call();
                            }));
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get());
        }
        return results;
    }
}
