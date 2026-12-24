package family.fisa.hangangpay.domain.transaction.service.payment;

import family.fisa.hangangpay.client.bank.dto.BankTransactionStatusResponse;
import family.fisa.hangangpay.domain.merchant.code.MerchantErrorCode;
import family.fisa.hangangpay.domain.merchant.entity.Merchant;
import family.fisa.hangangpay.domain.merchant.repository.MerchantRepository;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.response.PaymentExecutionResponse;
import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.payment.*;
import family.fisa.hangangpay.domain.transaction.repository.TransactionRepository;
import family.fisa.hangangpay.domain.user.code.error.UserErrorCode;
import family.fisa.hangangpay.domain.user.entity.User;
import family.fisa.hangangpay.domain.user.repository.UserRepository;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.time.LocalDateTime;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class PaymentExecutionStateWriter {

    private static final int RECOVERY_ALERT_ATTEMPTS = 10;

    private final TransactionRepository transactionRepository;
    private final UserRepository userRepository;
    private final MerchantRepository merchantRepository;
    private final PasswordEncoder passwordEncoder;
    private final PaymentIdempotencyStore paymentIdempotencyStore;
    private final PaymentRateLimiter paymentRateLimiter;
    private final PaymentRequestHashGenerator paymentRequestHashGenerator;

    public PaymentExecutionPreparationResult prepareExecution(
            Long userId, Long partyId, String transactionUuid, String paymentPin) {
        Transaction transaction = getPaymentTransaction(transactionUuid);
        User user = getUser(userId);

        transaction.validateOwner(partyId);

        if (!user.matchesPaymentPin(paymentPin, passwordEncoder)) {
            throw new BusinessException(UserErrorCode.INVALID_PIN_NUMBER);
        }

        String requestHash = paymentRequestHashGenerator.generatePaymentExecuteHash(transaction);

        PaymentIdempotencyDecision decision =
                paymentIdempotencyStore.beginExecution(
                        transactionUuid, requestHash, transaction.getId());

        if (decision.type() == PaymentIdempotencyDecisionType.RETURN_SNAPSHOT) {
            return PaymentExecutionPreparationResult.snapshot(decision.responseSnapshot());
        }

        if (decision.type() == PaymentIdempotencyDecisionType.CONFLICT) {
            throw new BusinessException(TransactionErrorCode.IDEMPOTENCY_CONFLICT);
        }

        // 여기부터는 DB 상태로 판단한다. Redis 기록만 보면, 은행을 부르기 전에 거절된 요청(429 등)도 7일 동안 '처리 중'으로 보인다.
        switch (transaction.getStatus()) {
            case SUCCESS -> {
                return PaymentExecutionPreparationResult.snapshot(settledResponse(transaction));
            }
            case FAILED -> throw new BusinessException(TransactionErrorCode.PAYMENT_ALREADY_FAILED);
            case PROCESSING, UNKNOWN ->
                    throw new BusinessException(TransactionErrorCode.PAYMENT_ALREADY_PROCESSING);
            default -> transaction.validateExecutableStatus();
        }

        paymentRateLimiter.checkExecutionRateLimit(
                partyId, transaction.getToParty().getId(), transactionUuid);

        paymentRateLimiter.checkBankOutboundRateLimit();

        // 상태를 확인한 뒤 만료 배치가 먼저 끝났을 수 있다. PENDING일 때만 바꾸고, 바뀐 행이 없으면 은행을 부르지 않는다.
        if (transactionRepository.claimForExecution(transactionUuid, LocalDateTime.now()) == 0) {
            throw new BusinessException(TransactionErrorCode.INVALID_PAYMENT_STATUS);
        }

        return PaymentExecutionPreparationResult.prepared(
                PaymentExecutionPrepared.from(transaction, requestHash));
    }

    /** TTL 지난 PENDING 결제 intent를 한 번에 EXPIRED로 닫는다. 그 사이 실행이 시작된 결제는 조건에서 빠진다. */
    public int expireStaleIntents(LocalDateTime threshold, LocalDateTime now) {
        return transactionRepository.expireStalePendingPaymentIntents(threshold, now);
    }

    public PaymentExecutionResponse markUnknown(String transactionUuid) {
        Transaction transaction = getPaymentTransaction(transactionUuid);
        transaction.markUnknown();

        return PaymentExecutionResponse.from(transaction, null, LocalDateTime.now());
    }

    public PaymentExecutionResponse completeSuccess(
            String transactionUuid,
            String txHash,
            String bankTransactionId,
            LocalDateTime confirmedAt) {
        // 1. PROCESSING 상태 거래 조회
        Transaction transaction = getPaymentTransaction(transactionUuid);
        Merchant merchant = getMerchant(transaction.getToParty().getId());

        // 2. txHash, bankTransactionId 기록 후 SUCCESS 전환
        transaction.completeSuccessWithResponse(txHash, bankTransactionId);

        // 3. 승인번호 생성 — id는 createPaymentIntent 시점에 이미 채번됨
        transaction.assignApprovalNumber(makeApvNumber(transaction.getId()));

        return PaymentExecutionResponse.from(transaction, merchant.getMerchantName(), confirmedAt);
    }

    /** Bank가 결정적으로 거부한 경우 결제를 FAILED로 확정한다. */
    public void completeFailed(String transactionUuid) {
        Transaction transaction = getPaymentTransaction(transactionUuid);
        transaction.markFailed();
        log.warn("결제 실패 확정(FAILED). transactionUuid={}", transactionUuid);
    }

    /** 조회했지만 결과를 확정하지 못했을 때 횟수를 1 올린다. 한도에 닿으면 사람에게 알리고, 상태는 그대로 두어 조회를 계속한다. */
    public void incrementRecoveryAttempt(String transactionUuid) {
        transactionRepository.incrementReconcileAttempt(transactionUuid);

        int attempts = getPaymentTransaction(transactionUuid).getReconcileAttemptCount();
        if (attempts == RECOVERY_ALERT_ATTEMPTS) {
            log.error(
                    "[ALERT] 결제 결과를 {}번 조회해도 확정하지 못함 - 수기 확인 필요. transactionUuid={}",
                    attempts,
                    transactionUuid);
        }
    }

    /** 이미 확정된(SUCCESS/FAILED) 결제면 그 결과를 돌려준다. */
    public Optional<PaymentExecutionResponse> findSettledResult(
            Long partyId, String transactionUuid) {
        Transaction transaction = getPaymentTransaction(transactionUuid);
        transaction.validateOwner(partyId);

        if (transaction.getStatus() != TransactionStatus.SUCCESS
                && transaction.getStatus() != TransactionStatus.FAILED) {
            return Optional.empty();
        }
        return Optional.of(settledResponse(transaction));
    }

    public String prepareRecovery(Long partyId, String transactionUuid) {
        Transaction transaction = getPaymentTransaction(transactionUuid);

        transaction.validateOwner(partyId);
        transaction.validateRecoverableStatus();

        paymentRateLimiter.checkRecoveryRateLimit(partyId, transactionUuid);
        paymentRateLimiter.checkBankOutboundRateLimit();

        return transaction.getTransactionUuid();
    }

    public PaymentExecutionResponse applyRecoveryResult(
            String transactionUuid, BankTransactionStatusResponse bankStatus) {
        Transaction transaction = getPaymentTransaction(transactionUuid);

        if (bankStatus.status() == TransactionStatus.SUCCESS) {
            validateBankSuccessRecoveryResult(bankStatus);
            transaction.recoverSuccess(null, String.valueOf(bankStatus.bankTransactionId()));
            transaction.assignApprovalNumber(makeApvNumber(transaction.getId()));
        }

        if (bankStatus.status() == TransactionStatus.FAILED) {
            transaction.recoverFailed();
        }

        // PROCESSING(은행 아직 처리 중)이면 상태를 바꾸지 않고 현재 상태(UNKNOWN/PROCESSING) 그대로 반환한다.
        // → 복구 미완. 다음 복구/sweep에서 재시도된다. (별도 분기 불필요)

        Merchant merchant = getMerchant(transaction.getToParty().getId());

        return PaymentExecutionResponse.from(
                transaction, merchant.getMerchantName(), bankStatus.confirmedAt());
    }

    /**
     * 은행에 기록이 없는 결제를 처리한다. 마지막으로 상태가 바뀐 시각(은행을 부르기 직전이거나 UNKNOWN이 된 때)이 waitedSince보다 앞이면 FAILED로
     * 확정하고, 아니면 그대로 둔다.
     */
    public PaymentExecutionResponse applyMissingAtBank(
            String transactionUuid, LocalDateTime waitedSince) {
        Transaction transaction = getPaymentTransaction(transactionUuid);

        if (transaction.getUpdatedAt().isBefore(waitedSince)) {
            transaction.recoverFailed();
        }

        Merchant merchant = getMerchant(transaction.getToParty().getId());

        return PaymentExecutionResponse.from(transaction, merchant.getMerchantName(), null);
    }

    /** 내부 메소드 */
    private User getUser(Long userId) {
        return userRepository
                .findByIdWithParty(userId)
                .orElseThrow(() -> new BusinessException(UserErrorCode.USER_NOT_FOUND));
    }

    private Transaction getPaymentTransaction(String transactionUuid) {
        return transactionRepository
                .findByTransactionUuid(transactionUuid)
                .orElseThrow(() -> new BusinessException(TransactionErrorCode.PAYMENT_NOT_FOUND));
    }

    private Merchant getMerchant(Long partyId) {
        return merchantRepository
                .findByParty_Id(partyId)
                .orElseThrow(() -> new BusinessException(MerchantErrorCode.MERCHANT_NOT_FOUND));
    }

    /** 확정된 결제의 결과를 DB에 남은 값으로 만든다. 은행이 확정한 시각은 저장하지 않으므로 상태가 바뀐 시각을 넣는다. */
    private PaymentExecutionResponse settledResponse(Transaction transaction) {
        Merchant merchant = getMerchant(transaction.getToParty().getId());

        return PaymentExecutionResponse.from(
                transaction, merchant.getMerchantName(), transaction.getUpdatedAt());
    }

    private String makeApvNumber(Long id) {
        return "APV-" + LocalDateTime.now().getYear() + "-" + String.format("%08d", id);
    }

    private void validateBankSuccessRecoveryResult(BankTransactionStatusResponse bankStatus) {
        if (bankStatus.bankTransactionId() == null) {
            throw new BusinessException(TransactionErrorCode.PAYMENT_RECOVERY_RESULT_INVALID);
        }
    }
}
