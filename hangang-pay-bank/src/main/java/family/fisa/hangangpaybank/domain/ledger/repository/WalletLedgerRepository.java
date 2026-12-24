package family.fisa.hangangpaybank.domain.ledger.repository;

import family.fisa.hangangpaybank.domain.institution.entity.BankWallet;
import family.fisa.hangangpaybank.domain.ledger.entity.WalletLedger;
import java.math.BigDecimal;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WalletLedgerRepository extends JpaRepository<WalletLedger, Long> {

    Optional<WalletLedger> findByTransactionUuidAndBankWallet(
            String transactionUuid, BankWallet bankWallet);

    Optional<WalletLedger> findFirstByTransactionUuid(String transactionUuid);

    /** 한 결제에서 취소된 금액의 합. 취소 하나가 두 줄(가맹점 출금, 사용자 입금)로 남으므로 입금 줄만 더한다. */
    @Query(
            "SELECT COALESCE(SUM(w.amount), 0) FROM WalletLedger w"
                    + " WHERE w.originalTransactionUuid = :paymentUuid"
                    + " AND w.direction = WalletLedgerDirection.CREDIT"
                    + " AND w.status = WalletLedgerStatus.SUCCESS")
    BigDecimal sumCancelled(@Param("paymentUuid") String paymentUuid);
}
