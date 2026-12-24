package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import family.fisa.hangangpay.client.bank.BankClient;
import family.fisa.hangangpay.client.bank.dto.CancelRequest;
import family.fisa.hangangpay.client.bank.dto.CancelResponse;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentCancelRequest;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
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
    @DisplayName("같은 결제의 취소 10건이 동시에 와도 은행은 1번만 부른다")
    void cancel_simultaneously_callsBankOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);

        for (int round = 0; round < ROUNDS; round++) {
            Payer payer = fixture.savePayer();
            Long payment = savePayment(payer);
            simultaneously(pool, () -> cancel(payer, payment));
        }
        pool.shutdown();

        log.info("같은 결제의 취소 {}번, 한 번에 {}건: 은행 호출={}", ROUNDS, REQUESTS, bankCalls.get());
        assertThat(bankCalls).hasValue(ROUNDS);
    }

    private Long savePayment(Payer payer) {
        return fixture.transactionId(
                fixture.savePayment(payer, TransactionStatus.SUCCESS, LocalDateTime.now()));
    }

    private boolean cancel(Payer payer, Long payment) {
        try {
            transactionCommandService.executeCancel(
                    payer.merchantPartyId(), payment, new PaymentCancelRequest(PaymentFixture.PIN));
            return true;
        } catch (BusinessException e) {
            return false;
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
