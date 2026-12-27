package family.fisa.hangangpaybank.domain.ledger.entity;

import family.fisa.hangangpaybank.domain.institution.entity.BankWallet;
import family.fisa.hangangpaybank.global.entity.BaseEntity;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(
        name = "wallet_ledger",
        uniqueConstraints = @UniqueConstraint(columnNames = {"transaction_uuid", "bank_wallet_id"}),
        indexes =
                @Index(
                        name = "idx_wallet_ledger_original_transaction_uuid",
                        columnList = "original_transaction_uuid"))
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WalletLedger extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "transaction_uuid", nullable = false, length = 36)
    private String transactionUuid;

    /** 취소한 결제의 transactionUuid. 한 결제에서 취소된 금액을 더할 때 쓰므로 성공한 취소에만 남긴다. */
    @Column(name = "original_transaction_uuid", length = 36)
    private String originalTransactionUuid;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "bank_wallet_id", nullable = false)
    private BankWallet bankWallet;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private WalletLedgerDirection direction;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private WalletLedgerStatus status;

    @Column(nullable = false, precision = 20, scale = 4)
    private BigDecimal amount;

    @Column private LocalDateTime confirmedAt;

    public void confirm(WalletLedgerStatus newStatus, LocalDateTime at) {
        this.status = newStatus;
        this.confirmedAt = at;
    }
}
