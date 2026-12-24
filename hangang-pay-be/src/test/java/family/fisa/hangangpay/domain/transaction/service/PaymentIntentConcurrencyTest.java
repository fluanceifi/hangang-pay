package family.fisa.hangangpay.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import family.fisa.hangangpay.client.bank.BankClient;
import family.fisa.hangangpay.client.bank.dto.PaymentRequest;
import family.fisa.hangangpay.client.bank.dto.PaymentResponse;
import family.fisa.hangangpay.domain.transaction.PaymentFixture;
import family.fisa.hangangpay.domain.transaction.PaymentFixture.Payer;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentExecuteRequest;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentIntentCreateRequest;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyDecision;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentIdempotencyStore;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentLockManager;
import family.fisa.hangangpay.domain.transaction.internal.payment.PaymentRateLimiter;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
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

/** 같은 결제 시도가 동시에 오는 상황을 실제 MySQL에서 만든다. Redis는 항상 통과시켜 DB만으로 막히는지 본다. */
@Slf4j
@SpringBootTest
@ActiveProfiles({"test", "mysql-test"})
@Import(PaymentFixture.class)
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
class PaymentIntentConcurrencyTest {

    private static final int ROUNDS = 100;
    private static final int REQUESTS = 10;

    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private PaymentFixture fixture;

    @MockitoBean private PaymentRateLimiter paymentRateLimiter;
    @MockitoBean private PaymentLockManager paymentLockManager;
    @MockitoBean private PaymentIdempotencyStore paymentIdempotencyStore;
    @MockitoBean private BankClient bankClient;

    private final AtomicInteger bankCalls = new AtomicInteger();

    @Test
    @DisplayName("같은 키의 시도 10건이 동시에 와도 결제는 1건이고, 모두 실행해도 은행은 1번만 부른다")
    void sameKey_simultaneously_createsOnePaymentAndCallsBankOnce() throws Exception {
        givenCollaborators();
        ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
        int payments = 0;

        for (int round = 0; round < ROUNDS; round++) {
            Payer payer = fixture.savePayer();
            String key = UUID.randomUUID().toString();

            List<String> uuids = simultaneously(pool, i -> pressPay(payer, key));
            simultaneously(pool, i -> execute(payer, uuids.get(i)));

            assertThat(uuids).doesNotContainNull();
            payments += fixture.countPayments(payer);
        }
        pool.shutdown();

        log.info(
                "같은 시도 {}번, 한 번에 {}건: 저장된 결제={}, 은행 호출={}",
                ROUNDS,
                REQUESTS,
                payments,
                bankCalls.get());
        assertThat(payments).isEqualTo(ROUNDS);
        assertThat(bankCalls).hasValue(ROUNDS);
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
                            bankCalls.incrementAndGet();
                            return new PaymentResponse(
                                    request.transactionUuid(),
                                    "SUCCESS",
                                    LocalDateTime.now(),
                                    BigDecimal.ZERO,
                                    BigDecimal.ZERO);
                        });
    }

    private <T> List<T> simultaneously(ExecutorService pool, IntFunction<T> request)
            throws Exception {
        CyclicBarrier start = new CyclicBarrier(REQUESTS);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            int index = i;
            futures.add(
                    pool.submit(
                            () -> {
                                start.await();
                                return request.apply(index);
                            }));
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get());
        }
        return results;
    }

    private String pressPay(Payer payer, String key) {
        return transactionCommandService
                .createPaymentIntent(
                        payer.partyId(),
                        new PaymentIntentCreateRequest(
                                payer.merchantPartyId(), new BigDecimal("10000"), null, key))
                .transactionUuid();
    }

    private Void execute(Payer payer, String uuid) {
        try {
            transactionCommandService.executePayment(
                    payer.userId(),
                    payer.partyId(),
                    uuid,
                    new PaymentExecuteRequest(PaymentFixture.PIN));
        } catch (BusinessException e) {
            log.debug("실행이 멈춤. transactionUuid={}, code={}", uuid, e.getCode());
        }
        return null;
    }
}
