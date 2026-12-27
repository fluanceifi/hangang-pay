package family.fisa.hangangpay.domain.transaction.entity;

import family.fisa.hangangpay.domain.account.entity.Account;
import family.fisa.hangangpay.domain.party.entity.Party;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.user.code.error.UserErrorCode;
import family.fisa.hangangpay.domain.wallet.entity.Wallet;
import family.fisa.hangangpay.global.entity.BaseEntity;
import family.fisa.hangangpay.global.exception.BusinessException;
import jakarta.persistence.*;
import java.math.BigDecimal;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 거래 통합 Entity.
 *
 * <p>거래 종류(transaction_type)별 유효 필드 매트릭스:
 *
 * <pre>
 *                         | CHARGE | EXCHANGE | PAYMENT | CANCEL
 * fromParty               |   ✓    |    ✓     |    ✓    |   ✓
 * toParty                 |   -    |    -     |    ✓    |   ✓
 * fromAccount             |   ✓    |    -     |    -    |   -
 * toAccount               |   -    |    ✓     |    -    |   -
 * fromWallet              |   -    |    ✓     |    ✓    |   ✓
 * toWallet                |   ✓    |    -     |    ✓    |   ✓
 * amount                  |   ✓    |    ✓     |    ✓    |   ✓
 * discountAmount          |   ✓    |    ✓     |    -    |   -
 * discountRate            |   ✓    |    ✓     |    -    |   -
 * approvalNumber          |   -    |    ✓     |    ✓    |   ✓
 * itemName                |   -    |    -     |    ✓    |   -
 * requestKey              |   -    |    -     |    ✓    |   ✓
 * txHash                  |   ✓    |    ✓     |    ✓    |   ✓ (BankClient 응답에서 채움)
 * bankTransactionId       |   ✓    |    ✓     |    ✓    |   ✓
 * originalTransactionUuid |   -    |    -     |    -    |   ✓
 * prevTransactionUuid     |   -    |    -     |    -    |   ✓
 * </pre>
 *
 * <p>유효성은 정적 팩토리 메서드(forCharge/forExchange/forPayment/forCancel)에서 강제.
 */
@Entity
@Table(
        name = "transaction",
        uniqueConstraints =
                @UniqueConstraint(
                        name = "uk_transaction_from_party_request_key",
                        columnNames = {"from_party_id", "request_key"}),
        indexes =
                @Index(
                        name = "idx_transaction_original_transaction_uuid",
                        columnList = "original_transaction_uuid"))
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Transaction extends BaseEntity {

    /** 사건 식별자 (물리적 PK) */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 비즈니스 거래 식별자 (프론트 생성 멱등키) */
    @Column(name = "transaction_uuid", nullable = false, unique = true, length = 36)
    private String transactionUuid;

    /** CANCEL 전용 - 원본 PAYMENT의 transaction_uuid 참조 */
    @Column(name = "original_transaction_uuid", length = 36)
    private String originalTransactionUuid;

    /** CANCEL 전용 - 바로 앞에 성공한 거래. 첫 취소면 원본 PAYMENT, 그다음부터는 마지막으로 성공한 CANCEL */
    @Column(name = "prev_transaction_uuid", length = 36)
    private String prevTransactionUuid;

    /** 거래 종류 (CHARGE / EXCHANGE / PAYMENT / CANCEL) */
    @Enumerated(EnumType.STRING)
    @Column(name = "transaction_type", nullable = false, length = 20)
    private TransactionType transactionType;

    /** 거래 상태 (PENDING / SUCCESS / FAILED) */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private TransactionStatus status;

    /** 출발 사용자 */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "from_party_id")
    private Party fromParty;

    /** 도착 사용자 (PAYMENT/CANCEL 전용) */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "to_party_id")
    private Party toParty;

    /** 출금 계좌 (CHARGE 전용) */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "from_account_id")
    private Account fromAccount;

    /** 입금 계좌 (EXCHANGE 전용) */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "to_account_id")
    private Account toAccount;

    /** 출금 지갑 (EXCHANGE/PAYMENT/CANCEL) */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "from_wallet_id")
    private Wallet fromWallet;

    /** 입금 지갑 (CHARGE/PAYMENT/CANCEL) */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "to_wallet_id")
    private Wallet toWallet;

    /** 거래 금액 */
    @Column(name = "amount", nullable = false, precision = 18, scale = 2)
    private BigDecimal amount;

    /** 할인 금액 (CHARGE/EXCHANGE 전용) */
    @Column(name = "discount_amount", precision = 18, scale = 2)
    private BigDecimal discountAmount;

    /** 할인율 (CHARGE/EXCHANGE 전용) */
    @Column(name = "discount_rate", precision = 5, scale = 2)
    private BigDecimal discountRate;

    /** PAYMENT/CANCEL/EXCHANGE 전용 - 승인번호 (APV-YYYY-NNNNNNNN) */
    @Column(name = "approval_number", unique = true, length = 50)
    private String approvalNumber;

    /** PAYMENT 전용 - 상품명 */
    @Column(name = "item_name", length = 100)
    private String itemName;

    /** PAYMENT/CANCEL 전용 - 결제창과 취소 화면이 만든 요청 키. 한 요청자의 같은 키는 한 건만 저장된다 */
    @Column(name = "request_key", length = 36)
    private String requestKey;

    /** 블록체인 증거 (blockchain_ledger 매칭 키, FK 없음) */
    @Column(name = "tx_hash", length = 100)
    private String txHash;

    /**
     * 은행 거래 ID (PAYMENT/CANCEL: blockchain_ledger.id, CHARGE/EXCHANGE: account_ledger.id, FK 없음)
     */
    @Column(name = "bank_transaction_id", length = 100)
    private String bankTransactionId;

    /** reconcile 시도 횟수 - 임계값 도달 시 배치 대상에서 제외 */
    @Column(name = "reconcile_attempt_count", nullable = false)
    @Builder.Default
    private Integer reconcileAttemptCount = 0;

    /** CHARGE: 계좌 → 토큰 mint */
    public static Transaction forCharge(
            String transactionUuid,
            Party fromParty,
            Account fromAccount,
            Wallet toWallet,
            BigDecimal amount,
            BigDecimal discountAmount,
            BigDecimal discountRate) {
        return Transaction.builder()
                .transactionUuid(transactionUuid)
                .transactionType(TransactionType.CHARGE)
                .status(TransactionStatus.PENDING)
                .fromParty(fromParty)
                .fromAccount(fromAccount)
                .toWallet(toWallet)
                .amount(amount)
                .discountAmount(discountAmount)
                .discountRate(discountRate)
                .build();
    }

    /** EXCHANGE: 토큰 burn → 계좌 입금 */
    public static Transaction forExchange(
            String transactionUuid,
            Party fromParty,
            Wallet fromWallet,
            Account toAccount,
            BigDecimal amount,
            BigDecimal discountAmount,
            BigDecimal discountRate) {
        return Transaction.builder()
                .transactionUuid(transactionUuid)
                .transactionType(TransactionType.EXCHANGE)
                .status(TransactionStatus.PENDING)
                .fromParty(fromParty)
                .fromWallet(fromWallet)
                .toAccount(toAccount)
                .amount(amount)
                .discountAmount(discountAmount)
                .discountRate(discountRate)
                .build();
    }

    /** PAYMENT: 지갑 → 지갑 transfer */
    public static Transaction forPayment(
            String transactionUuid,
            Party fromParty,
            Party toParty,
            Wallet fromWallet,
            Wallet toWallet,
            BigDecimal amount,
            String approvalNumber,
            String itemName) {
        return Transaction.builder()
                .transactionUuid(transactionUuid)
                .transactionType(TransactionType.PAYMENT)
                .status(TransactionStatus.PENDING)
                .fromParty(fromParty)
                .toParty(toParty)
                .fromWallet(fromWallet)
                .toWallet(toWallet)
                .amount(amount)
                .approvalNumber(approvalNumber)
                .itemName(itemName)
                .build();
    }

    /** CANCEL: PAYMENT 역방향 transfer. 결제 금액의 일부만 취소할 수 있다 */
    public Transaction createCancel(
            String cancelUuid, String prevTransactionUuid, BigDecimal amount) {
        return Transaction.builder()
                .transactionUuid(cancelUuid)
                .originalTransactionUuid(this.transactionUuid)
                .prevTransactionUuid(prevTransactionUuid)
                .transactionType(TransactionType.CANCEL)
                .status(TransactionStatus.PENDING)
                .fromParty(this.toParty) // toParty = 기존 가맹점
                .toParty(this.fromParty) // fromParty = 기존 소비자
                .fromWallet(this.toWallet) // 기존 가맹점
                .toWallet(this.fromWallet) // 기존 소비자
                .amount(amount)
                .approvalNumber(null) // save 이후 생성
                .build();
    }

    /** BankClient 응답을 반영해 성공 상태로 마무리 (JPA 변경감지) */
    public void completeSuccessWithResponse(String txHash, String bankTransactionId) {
        this.txHash = txHash;
        this.bankTransactionId = bankTransactionId;
        this.status = TransactionStatus.SUCCESS;
    }

    /** 거래 실패 마킹 (JPA 변경감지) */
    public void markFailed() {
        this.status = TransactionStatus.FAILED;
    }

    /** 트랜잭션 상태 전이 메서드 */
    public void markProcessing() {
        this.status = TransactionStatus.PROCESSING;
    }

    /** intent가 TTL 내 실행되지 않아 만료됨 */
    public void markExpired() {
        this.status = TransactionStatus.EXPIRED;
    }

    /** 결제 가능한 상태인지 검증 */
    public void validateExecutableBy(Long partyId) {
        validateOwner(partyId);
        validateExecutableStatus();
    }

    /** 결제 요청자가 거래 소유자인지 검증 */
    public void validateOwner(Long partyId) {
        if (!this.fromParty.getId().equals(partyId)) {
            throw new BusinessException(UserErrorCode.NOT_OWNER);
        }
    }

    /** 결제 실행 가능한 상태인지 검증 */
    public void validateExecutableStatus() {
        if (this.status == TransactionStatus.EXPIRED) {
            throw new BusinessException(TransactionErrorCode.PAYMENT_INTENT_EXPIRED);
        }
        if (this.status != TransactionStatus.PENDING) {
            throw new BusinessException(TransactionErrorCode.INVALID_PAYMENT_STATUS);
        }
    }

    /** 네트워크 오류로 인한 확인 불가 상태 */
    public void markUnknown() {
        this.status = TransactionStatus.UNKNOWN;
    }

    /** UNKNOWN/PROCESSING 결제만 Bank 상태 조회로 복구할 수 있다. */
    public void validateRecoverableStatus() {
        if (this.status != TransactionStatus.UNKNOWN
                && this.status != TransactionStatus.PROCESSING) {
            throw new BusinessException(TransactionErrorCode.PAYMENT_NOT_RECOVERABLE);
        }
    }

    /** Bank 조회 결과가 SUCCESS면 로컬 거래도 성공으로 확정한다. */
    public void recoverSuccess(String txHash, String bankTransactionId) {
        this.txHash = txHash;
        this.bankTransactionId = bankTransactionId;
        this.status = TransactionStatus.SUCCESS;
    }

    /** Bank 조회 결과가 FAILED면 로컬 거래도 실패로 확정한다. */
    public void recoverFailed() {
        this.status = TransactionStatus.FAILED;
    }

    /** reconcile 시도 횟수 1 증가 (JPA 변경감지) */
    public void incrementReconcileAttempt() {
        this.reconcileAttemptCount = this.reconcileAttemptCount + 1;
    }

    /** 취소 요청자가 원본 결제의 수신 가맹점인지 검증 */
    public void validateMerchantIsReceiver(Long merchantPartyId) {
        if (!this.toParty.getId().equals(merchantPartyId)) {
            throw new BusinessException(TransactionErrorCode.PAYMENT_CANCEL_FORBIDDEN);
        }
    }

    /** 취소 가능한 거래인지 검증 - PAYMENT +SUCCESS 조합에만 허용 */
    public void validateCancellable() {
        if (this.transactionType != TransactionType.PAYMENT
                || this.status != TransactionStatus.SUCCESS) {
            throw new BusinessException(TransactionErrorCode.PAYMENT_NOT_CANCELLABLE);
        }
    }

    /** 화면이 만든 요청 키 세팅 */
    public void assignRequestKey(String requestKey) {
        this.requestKey = requestKey;
    }

    /** id 확보 후, 승인번호 세팅 - forCancel 팩토리에서는 id가 없으므로 별도 메서드 사용 */
    public void assignApprovalNumber(String approvalNumber) {
        this.approvalNumber = approvalNumber;
    }
}
