package family.fisa.hangangpay.domain.transaction;

import family.fisa.hangangpay.domain.institution.entity.Institution;
import family.fisa.hangangpay.domain.merchant.entity.Merchant;
import family.fisa.hangangpay.domain.party.entity.Party;
import family.fisa.hangangpay.domain.party.entity.PartyType;
import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.user.entity.User;
import family.fisa.hangangpay.domain.wallet.entity.Wallet;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

/** 실제 DB를 쓰는 결제 시험에 필요한 사용자, 가맹점, 결제를 만든다. 만든 데이터는 바로 커밋된다. */
@TestComponent
@RequiredArgsConstructor
public class PaymentFixture {

    public static final String PIN = "123456";

    // 비밀번호 확인에 걸리는 시간은 시험과 관계가 없어 가장 가벼운 값으로 둔다
    private static final String PIN_HASH = new BCryptPasswordEncoder(4).encode(PIN);

    private final EntityManager entityManager;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;

    public record Payer(Long userId, Long partyId, Long merchantPartyId) {}

    public record Cancelled(
            String transactionUuid, String prevTransactionUuid, BigDecimal amount) {}

    public Payer savePayer() {
        return transactionTemplate.execute(
                status -> {
                    String key = UUID.randomUUID().toString().substring(0, 8);
                    Party party = Party.of(PartyType.USER);
                    Party merchantParty = Party.of(PartyType.MERCHANT);
                    entityManager.persist(party);
                    entityManager.persist(merchantParty);
                    User user =
                            User.builder()
                                    .party(party)
                                    .username("김한강")
                                    .passwordHash("password-hash")
                                    .paymentPinHash(PIN_HASH)
                                    .phoneNumber("010-" + key)
                                    .build();
                    entityManager.persist(user);
                    entityManager.persist(
                            Merchant.builder()
                                    .party(merchantParty)
                                    .username("merchant-" + key)
                                    .passwordHash("password-hash")
                                    .paymentPinHash(PIN_HASH)
                                    .businessNumber("biz-" + key)
                                    .merchantName("성수 한강카페")
                                    .ownerName("김한강")
                                    .build());
                    saveWallet(party, "0x-user-" + key);
                    saveWallet(merchantParty, "0x-merchant-" + key);
                    return new Payer(user.getId(), party.getId(), merchantParty.getId());
                });
    }

    /** changedAt에 만들어져 그때 이 상태가 된 결제를 저장한다. */
    public String savePayment(Payer payer, TransactionStatus status, LocalDateTime changedAt) {
        String uuid = UUID.randomUUID().toString();
        transactionTemplate.executeWithoutResult(
                ignored -> {
                    entityManager.persist(
                            Transaction.forPayment(
                                    uuid,
                                    entityManager.getReference(Party.class, payer.partyId()),
                                    entityManager.getReference(
                                            Party.class, payer.merchantPartyId()),
                                    wallet(payer.partyId()),
                                    wallet(payer.merchantPartyId()),
                                    new BigDecimal("10000"),
                                    null,
                                    "아메리카노"));
                    entityManager.flush();
                    changeStatus(uuid, status, changedAt);
                });
        return uuid;
    }

    /** changedAt에 이 상태가 된 전액 취소를 저장한다. */
    public String saveCancel(
            String originalUuid, TransactionStatus status, LocalDateTime changedAt) {
        String uuid = UUID.randomUUID().toString();
        transactionTemplate.executeWithoutResult(
                ignored -> {
                    Transaction original =
                            entityManager.find(Transaction.class, transactionId(originalUuid));
                    entityManager.persist(
                            original.createCancel(uuid, originalUuid, original.getAmount()));
                    entityManager.flush();
                    changeStatus(uuid, status, changedAt);
                });
        return uuid;
    }

    public Long transactionId(String uuid) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM transaction WHERE transaction_uuid = ?", Long.class, uuid);
    }

    public TransactionStatus status(String uuid) {
        return TransactionStatus.valueOf(
                jdbcTemplate.queryForObject(
                        "SELECT status FROM transaction WHERE transaction_uuid = ?",
                        String.class,
                        uuid));
    }

    public String approvalNumber(String uuid) {
        return jdbcTemplate.queryForObject(
                "SELECT approval_number FROM transaction WHERE transaction_uuid = ?",
                String.class,
                uuid);
    }

    /** 취소가 가리키는, 바로 앞에 성공한 거래 */
    public String prevTransactionUuid(String uuid) {
        return jdbcTemplate.queryForObject(
                "SELECT prev_transaction_uuid FROM transaction WHERE transaction_uuid = ?",
                String.class,
                uuid);
    }

    /** 이 결제에서 성공한 취소, 만들어진 순서 */
    public List<Cancelled> successCancels(String originalUuid) {
        return jdbcTemplate.query(
                "SELECT transaction_uuid, prev_transaction_uuid, amount FROM transaction"
                        + " WHERE original_transaction_uuid = ? AND status = 'SUCCESS' ORDER BY id",
                (row, index) ->
                        new Cancelled(row.getString(1), row.getString(2), row.getBigDecimal(3)),
                originalUuid);
    }

    public TransactionStatus cancelStatus(String originalUuid) {
        return TransactionStatus.valueOf(
                jdbcTemplate.queryForObject(
                        "SELECT status FROM transaction WHERE original_transaction_uuid = ?",
                        String.class,
                        originalUuid));
    }

    public int countPayments(Payer payer) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM transaction WHERE from_party_id = ?",
                Integer.class,
                payer.partyId());
    }

    public void deleteAll() {
        for (String table :
                List.of("transaction", "wallet", "users", "merchant", "institution", "party")) {
            jdbcTemplate.update("DELETE FROM " + table);
        }
    }

    public void changeStatus(String uuid, TransactionStatus status, LocalDateTime changedAt) {
        jdbcTemplate.update(
                "UPDATE transaction SET status = ?, created_at = ?, updated_at = ?"
                        + " WHERE transaction_uuid = ?",
                status.name(),
                changedAt,
                changedAt,
                uuid);
    }

    private void saveWallet(Party party, String address) {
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
        entityManager.persist(
                Wallet.builder().party(party).institution(institution).address(address).build());
    }

    private Wallet wallet(Long partyId) {
        return entityManager
                .createQuery("SELECT w FROM Wallet w WHERE w.party.id = :partyId", Wallet.class)
                .setParameter("partyId", partyId)
                .getSingleResult();
    }
}
