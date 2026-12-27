package family.fisa.hangangpaybank.domain.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

import family.fisa.hangangpaybank.domain.blockchain.service.ContractCallService;
import family.fisa.hangangpaybank.domain.blockchainoutbox.port.BlockchainSyncMessagePublisher;
import family.fisa.hangangpaybank.domain.institution.entity.BankAccount;
import family.fisa.hangangpaybank.domain.institution.repository.BankAccountRepository;
import family.fisa.hangangpaybank.domain.institution.repository.BankWalletRepository;
import family.fisa.hangangpaybank.domain.transaction.BankFixture;
import family.fisa.hangangpaybank.domain.transaction.code.error.TransactionErrorCode;
import family.fisa.hangangpaybank.domain.transaction.dto.request.CancelRequest;
import family.fisa.hangangpaybank.domain.transaction.dto.request.ChargeRequest;
import family.fisa.hangangpaybank.domain.transaction.dto.request.ExchangeRequest;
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
import org.web3j.protocol.core.methods.response.TransactionReceipt;

/** 결제와 충전이 잠그는 범위를 실제 MySQL에서 확인한다. H2는 잠그는 방식이 달라 같은 문제가 나타나지 않는다. */
@Slf4j
@SpringBootTest
@ActiveProfiles({"test", "mysql-test"})
@Import(BankFixture.class)
@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
class WalletLockConcurrencyTest {

    private static final int REQUESTS = 10;

    @Autowired private PaymentExecutionService paymentExecutionService;
    @Autowired private TransactionCommandService transactionCommandService;
    @Autowired private ExchangeOrchestrator exchangeOrchestrator;
    @Autowired private BankAccountRepository bankAccountRepository;
    @Autowired private BankWalletRepository bankWalletRepository;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private BankFixture fixture;

    @MockitoBean private ContractCallService contractCallService;
    @MockitoBean private BlockchainSyncMessagePublisher publisher;

    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        given(contractCallService.isMerchant(any())).willReturn(true);
        TransactionReceipt receipt = new TransactionReceipt();
        receipt.setBlockNumber("0x1");
        given(contractCallService.charge(any(), any(), any())).willReturn(receipt);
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

        assertSucceedsWhile(
                () -> bankWalletRepository.findByWalletAddressWithLock(busyWallet),
                () -> paymentExecutionService.payment(request));
    }

    @Test
    @DisplayName("한 계좌가 처리 중이어도 다른 계좌의 충전은 기다리지 않는다")
    void charge_doesNotWaitForOtherAccounts() throws Exception {
        BankAccount busyAccount = fixture.saveAccount(10_000);
        ChargeRequest request = charge(fixture.saveAccount(10_000), fixture.saveWallet(0), 1_000);

        assertSucceedsWhile(
                () ->
                        bankAccountRepository.findByInstitution_IdAndAccountNumberWithLock(
                                busyAccount.getInstitution().getId(),
                                busyAccount.getAccountNumber()),
                () -> transactionCommandService.charge(request));
    }

    @Test
    @DisplayName("같은 사람의 충전과 환전이 겹쳐도 교착 없이 금액이 맞는다")
    void chargesAndExchanges_ofSameUser_doNotDeadlock() throws Exception {
        BankAccount account = fixture.saveAccount(100_000);
        String wallet = fixture.saveWallet(100_000);

        for (int round = 0; round < 10; round++) {
            List<Runnable> work = new ArrayList<>();
            for (int i = 0; i < REQUESTS / 2; i++) {
                ChargeRequest charge = charge(account, wallet, 1_000);
                ExchangeRequest exchange = exchange(wallet, account, 1_000);
                work.add(() -> transactionCommandService.charge(charge));
                work.add(() -> exchangeOrchestrator.exchange(exchange));
            }
            assertThat(simultaneously(work)).isEmpty();
        }

        assertThat(fixture.balance(account)).isEqualTo(100_000);
        assertThat(fixture.balance(wallet)).isEqualTo(100_000);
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
        String user = fixture.saveWallet(15_000);
        String merchant = fixture.saveWallet(5_000);
        List<Runnable> work = new ArrayList<>();
        for (int i = 0; i < REQUESTS / 2; i++) {
            PaymentRequest payment = payment(user, merchant, 1_000);
            PaymentRequest cancelled = payment(user, merchant, 1_000);
            paymentExecutionService.payment(cancelled);
            CancelRequest cancel = cancel(cancelled, 1_000);
            work.add(() -> paymentExecutionService.payment(payment));
            work.add(() -> paymentExecutionService.cancel(cancel));
        }

        for (int round = 0; round < 10; round++) {
            assertThat(simultaneously(work)).isEmpty();
        }

        assertThat(fixture.balance(user)).isEqualTo(10_000);
        assertThat(fixture.balance(merchant)).isEqualTo(10_000);
    }

    @Test
    @DisplayName("10,000원 결제에 3,000원 취소 10건이 동시에 와도 3건만 성공하고 나머지는 금액 초과다")
    void cancels_ofSamePayment_neverExceedPayment() throws Exception {
        int rounds = 100;
        int exceeded = 0;
        long largest = 0;
        List<Throwable> failures = new ArrayList<>();

        for (int round = 0; round < rounds; round++) {
            String user = fixture.saveWallet(10_000);
            PaymentRequest payment = payment(user, fixture.saveWallet(90_000), 10_000);
            paymentExecutionService.payment(payment);

            failures.addAll(
                    simultaneously(
                            IntStream.range(0, REQUESTS)
                                    .mapToObj(i -> cancel(payment, 3_000))
                                    .<Runnable>map(r -> () -> paymentExecutionService.cancel(r))
                                    .toList()));

            long cancelled = fixture.balance(user);
            largest = Math.max(largest, cancelled);
            if (cancelled > 10_000) {
                exceeded++;
            }
        }

        log.info(
                "동시 취소 {}회차, 한 번에 {}건: 결제 금액 초과={}, 가장 많이 취소된 금액={}",
                rounds,
                REQUESTS,
                exceeded,
                largest);
        assertThat(exceeded).isZero();
        assertThat(largest).isEqualTo(9_000);
        assertThat(failures)
                .hasSize(rounds * 7)
                .allSatisfy(
                        failure ->
                                assertThat(failure)
                                        .hasFieldOrPropertyWithValue(
                                                "code",
                                                TransactionErrorCode.CANCEL_AMOUNT_EXCEEDED));
    }

    /** 다른 트랜잭션이 행을 잠그고 있는 동안에도 요청이 끝나는지 확인한다. */
    private void assertSucceedsWhile(Runnable lock, Runnable request) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        pool.submit(
                () ->
                        transactionTemplate.executeWithoutResult(
                                status -> {
                                    lock.run();
                                    locked.countDown();
                                    await(done);
                                }));
        locked.await();

        try {
            assertThat(pool.submit(request)).succeedsWithin(Duration.ofSeconds(3));
        } finally {
            done.countDown();
        }
    }

    private static ChargeRequest charge(BankAccount from, String to, long amount) {
        return new ChargeRequest(
                UUID.randomUUID().toString(),
                from.getInstitution().getId(),
                from.getAccountNumber(),
                to,
                BigDecimal.valueOf(amount),
                BigDecimal.valueOf(amount));
    }

    private static ExchangeRequest exchange(String from, BankAccount to, long amount) {
        return new ExchangeRequest(
                UUID.randomUUID().toString(),
                to.getInstitution().getId(),
                from,
                to.getAccountNumber(),
                BigDecimal.valueOf(amount));
    }

    private static PaymentRequest payment(String from, String to, long amount) {
        return new PaymentRequest(
                UUID.randomUUID().toString(), from, to, BigDecimal.valueOf(amount));
    }

    private static CancelRequest cancel(PaymentRequest payment, long amount) {
        return new CancelRequest(
                UUID.randomUUID().toString(),
                payment.transactionUuid(),
                payment.toWalletAddress(),
                payment.fromWalletAddress(),
                BigDecimal.valueOf(amount));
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
