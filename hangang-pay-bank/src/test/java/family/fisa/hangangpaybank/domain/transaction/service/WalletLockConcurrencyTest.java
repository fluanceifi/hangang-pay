package family.fisa.hangangpaybank.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import family.fisa.hangangpaybank.domain.blockchain.service.ContractCallService;
import family.fisa.hangangpaybank.domain.blockchainoutbox.port.BlockchainSyncMessagePublisher;
import family.fisa.hangangpaybank.domain.institution.repository.BankWalletRepository;
import family.fisa.hangangpaybank.domain.transaction.BankFixture;
import family.fisa.hangangpaybank.domain.transaction.dto.request.CancelRequest;
import family.fisa.hangangpaybank.domain.transaction.dto.request.PaymentRequest;
import family.fisa.hangangpaybank.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/** 결제가 잠그는 범위를 실제 MySQL에서 확인한다. H2는 잠그는 방식이 달라 같은 문제가 나타나지 않는다. */
@Slf4j
@SpringBootTest
@ActiveProfiles({"test", "mysql-test"})
@Import(BankFixture.class)
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
class WalletLockConcurrencyTest {

    private static final int REQUESTS = 10;

    @Autowired private PaymentExecutionService paymentExecutionService;
    @Autowired private BankWalletRepository bankWalletRepository;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private BankFixture fixture;

    @MockitoBean private ContractCallService contractCallService;
    @MockitoBean private BlockchainSyncMessagePublisher publisher;

    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        given(contractCallService.isMerchant(any())).willReturn(true);
        pool = Executors.newFixedThreadPool(REQUESTS);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        fixture.deleteAll();
    }

    @Test
    @DisplayName("한 지갑이 처리 중이어도 다른 지갑의 결제는 기다리지 않는다")
    void payment_doesNotWaitForOtherWallets() throws Exception {
        String busyWallet = fixture.saveWallet(10_000);
        PaymentRequest request = payment(fixture.saveWallet(10_000), fixture.saveWallet(0), 1_000);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        pool.submit(
                () ->
                        transactionTemplate.executeWithoutResult(
                                status -> {
                                    bankWalletRepository.findByWalletAddressWithLock(busyWallet);
                                    locked.countDown();
                                    await(done);
                                }));
        locked.await();

        try {
            assertThat(pool.submit(() -> paymentExecutionService.payment(request)))
                    .succeedsWithin(Duration.ofSeconds(3));
        } finally {
            done.countDown();
        }
    }

    @Test
    @DisplayName("처음 결제하는 지갑들이 동시에 결제해도 교착 없이 모두 성공한다")
    void firstPayments_simultaneously_doNotDeadlock() throws Exception {
        int rounds = 30;
        List<Throwable> failures = new ArrayList<>();

        for (int round = 0; round < rounds; round++) {
            failures.addAll(
                    simultaneously(
                            IntStream.range(0, REQUESTS)
                                    .mapToObj(
                                            i ->
                                                    payment(
                                                            fixture.saveWallet(1_000),
                                                            fixture.saveWallet(0),
                                                            1_000))
                                    .<Runnable>map(r -> () -> paymentExecutionService.payment(r))
                                    .toList()));
        }

        log.info("처음 결제하는 지갑 {}개: 실패={}", rounds * REQUESTS, failures.size());
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("같은 지갑에서 동시에 결제하면 잔액만큼만 성공하고 나머지는 잔액 부족이다")
    void payments_fromSameWallet_succeedOnlyWithinBalance() throws Exception {
        String user = fixture.saveWallet(5_000);
        List<String> merchants =
                IntStream.range(0, REQUESTS).mapToObj(i -> fixture.saveWallet(0)).toList();

        List<Throwable> failures =
                simultaneously(
                        merchants.stream()
                                .map(merchant -> payment(user, merchant, 1_000))
                                .<Runnable>map(r -> () -> paymentExecutionService.payment(r))
                                .toList());

        assertThat(failures).hasSize(5).hasOnlyElementsOfType(BusinessException.class);
        assertThat(fixture.balance(user)).isZero();
        assertThat(merchants.stream().mapToLong(fixture::balance).sum()).isEqualTo(5_000);
    }

    @Test
    @DisplayName("같은 사용자와 가맹점의 결제와 취소가 섞여도 교착 없이 금액이 맞는다")
    void paymentsAndCancels_mixed_doNotDeadlock() throws Exception {
        String user = fixture.saveWallet(10_000);
        String merchant = fixture.saveWallet(10_000);
        List<Runnable> work = new ArrayList<>();
        for (int i = 0; i < REQUESTS / 2; i++) {
            PaymentRequest payment = payment(user, merchant, 1_000);
            CancelRequest cancel =
                    new CancelRequest(
                            UUID.randomUUID().toString(),
                            UUID.randomUUID().toString(),
                            merchant,
                            user,
                            BigDecimal.valueOf(1_000));
            work.add(() -> paymentExecutionService.payment(payment));
            work.add(() -> paymentExecutionService.cancel(cancel));
        }

        for (int round = 0; round < 10; round++) {
            assertThat(simultaneously(work)).isEmpty();
        }

        assertThat(fixture.balance(user)).isEqualTo(10_000);
        assertThat(fixture.balance(merchant)).isEqualTo(10_000);
    }

    private static PaymentRequest payment(String from, String to, long amount) {
        return new PaymentRequest(
                UUID.randomUUID().toString(), from, to, BigDecimal.valueOf(amount));
    }

    /** 모두 준비된 뒤 한꺼번에 실행하고, 실패한 것의 예외를 돌려준다. */
    private List<Throwable> simultaneously(List<Runnable> requests) throws Exception {
        CyclicBarrier start = new CyclicBarrier(requests.size());
        List<Future<Throwable>> futures = new ArrayList<>();
        for (Runnable request : requests) {
            futures.add(
                    pool.submit(
                            () -> {
                                start.await();
                                try {
                                    request.run();
                                    return null;
                                } catch (RuntimeException e) {
                                    return e;
                                }
                            }));
        }
        List<Throwable> failures = new ArrayList<>();
        for (Future<Throwable> future : futures) {
            Throwable failure = future.get();
            if (failure != null) {
                failures.add(failure);
            }
        }
        return failures;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
