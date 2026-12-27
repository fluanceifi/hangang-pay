package family.fisa.hangangpaybank.domain.transaction;

import family.fisa.hangangpaybank.domain.institution.entity.BankAccount;
import family.fisa.hangangpaybank.domain.institution.entity.BankWallet;
import family.fisa.hangangpaybank.domain.institution.entity.Contract;
import family.fisa.hangangpaybank.domain.institution.entity.ContractType;
import family.fisa.hangangpaybank.domain.institution.entity.Institution;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** 실제 DB를 쓰는 은행 시험에 필요한 지갑과 계좌를 만든다. 만든 데이터는 바로 커밋된다. */
@TestComponent
@RequiredArgsConstructor
public class BankFixture {

    private final EntityManager entityManager;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public String saveWallet(long balance) {
        String address = "0x" + UUID.randomUUID().toString().replace("-", "");
        transactionTemplate.executeWithoutResult(
                status ->
                        entityManager.persist(
                                BankWallet.builder()
                                        .institution(institution())
                                        .walletAddress(address)
                                        .encryptedPrivateKey("encrypted-key")
                                        .balance(BigDecimal.valueOf(balance))
                                        .build()));
        return address;
    }

    public BankAccount saveAccount(long balance) {
        return transactionTemplate.execute(
                status -> {
                    BankAccount account =
                            BankAccount.builder()
                                    .institution(institution())
                                    .accountNumber(UUID.randomUUID().toString())
                                    .balance(BigDecimal.valueOf(balance))
                                    .build();
                    entityManager.persist(account);
                    return account;
                });
    }

    public long balance(String address) {
        return jdbcTemplate
                .queryForObject(
                        "SELECT balance FROM bank_wallet WHERE wallet_address = ?",
                        BigDecimal.class,
                        address)
                .longValueExact();
    }

    public long balance(BankAccount account) {
        return jdbcTemplate
                .queryForObject(
                        "SELECT balance FROM bank_account WHERE id = ?",
                        BigDecimal.class,
                        account.getId())
                .longValueExact();
    }

    public void deleteAll() {
        for (String table :
                List.of(
                        "blockchain_outbox",
                        "blockchain_ledger",
                        "blockchain_ordering_state",
                        "wallet_ledger",
                        "account_ledger",
                        "bank_wallet",
                        "bank_account",
                        "contract",
                        "institution")) {
            jdbcTemplate.update("DELETE FROM " + table);
        }
    }

    private Institution institution() {
        return entityManager
                .createQuery("SELECT i FROM Institution i", Institution.class)
                .getResultStream()
                .findFirst()
                .orElseGet(
                        () -> {
                            Institution institution =
                                    Institution.builder()
                                            .institutionCode("020")
                                            .institutionName("우리은행")
                                            .build();
                            entityManager.persist(institution);
                            entityManager.persist(
                                    Contract.builder()
                                            .institution(institution)
                                            .name(ContractType.LOCAL_CURRENCY)
                                            .address("0xlocal-currency")
                                            .build());
                            return institution;
                        });
    }
}
