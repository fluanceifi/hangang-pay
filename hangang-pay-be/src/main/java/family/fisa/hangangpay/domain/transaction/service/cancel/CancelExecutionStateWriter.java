package family.fisa.hangangpay.domain.transaction.service.cancel;

import family.fisa.hangangpay.client.bank.dto.BankTransactionStatusResponse;
import family.fisa.hangangpay.domain.merchant.code.MerchantErrorCode;
import family.fisa.hangangpay.domain.merchant.entity.Merchant;
import family.fisa.hangangpay.domain.merchant.repository.MerchantRepository;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentCancelRequest;
import family.fisa.hangangpay.domain.transaction.dto.response.PaymentCancelResponse;
import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelChain;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelExecutionPreparationResult;
import family.fisa.hangangpay.domain.transaction.internal.cancel.CancelExecutionPrepared;
import family.fisa.hangangpay.domain.transaction.repository.TransactionRepository;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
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
public class CancelExecutionStateWriter {

    private static final int RECOVERY_ALERT_ATTEMPTS = 10;

    private final TransactionRepository transactionRepository;
    private final MerchantRepository merchantRepository;
    private final PasswordEncoder passwordEncoder;

    /**
     * 취소 사전 처리 - 검증 + CANCEL 저장 + 승인번호 + Processing 전환 이 메서드가 커밋되면, Bank 호출 전까지 CANCEL 레코드가 DB에
     * 남아있다. 네트워크 오류 시 스케줄러가 이를 복구하는 대상으로 인식할 수 있음.
     *
     * <p>같은 키로 이미 저장한 취소가 있으면 새로 만들지 않고 그 결과로 답한다.
     */
    public CancelExecutionPreparationResult prepareCancel(
            Long merchantPartyId, Long transactionId, PaymentCancelRequest request) {
        // 1. 원본 PAYMENT를 잠그며 조회 - 같은 결제의 취소는 여기서부터 한 건씩 처리된다.
        // 반드시 트랜잭션의 첫 조회여야 한다. 다른 조회가 먼저 나가면 그 시점의 데이터만 보여, 방금 끝난 취소를 빼고 합계를 낸다.
        Transaction original = getPaymentTransactionForUpdate(transactionId);

        // 2. 가맹점 소유권 검증 - 원본 PAYMENT의 toParty가 현재 가맹점인지 확인
        original.validateMerchantIsReceiver(merchantPartyId);

        // 3. 취소 가능 상태 검증 - PAYMENT + SUCCESS 조합만 취소 대상
        original.validateCancellable();

        // 4. 가맹점 PIN 검증
        Merchant merchant = getMerchant(merchantPartyId);

        if (!merchant.matchesPaymentPin(request.paymentPin(), passwordEncoder)) {
            throw new BusinessException(TransactionErrorCode.INVALID_PAYMENT_PIN);
        }

        // 5. 같은 키로 이미 저장한 CANCEL이면 그 상태로 답한다
        Optional<Transaction> sameRequest =
                transactionRepository.findByRequestKey(merchantPartyId, request.requestKey());
        if (sameRequest.isPresent()) {
            validateSameContent(sameRequest.get(), original, request.amount());
            return CancelExecutionPreparationResult.snapshot(answerSameRequest(sameRequest.get()));
        }

        // 6. 남은 금액 확인 - 결과를 모르는 CANCEL이 있으면 남은 금액을 정할 수 없어 받지 않는다
        CancelChain chain = getCancelChain(original);
        if (chain.hasUnfinished()) {
            throw new BusinessException(TransactionErrorCode.CANCEL_ALREADY_PROCESSING);
        }
        validateRemaining(chain.remainingAmount(), request.amount());

        // 7.CANCEL 거래 생성 - 방향 (가맹점 -> 소비자)
        String cancelUuid = UUID.randomUUID().toString();
        Transaction cancelTx =
                original.createCancel(cancelUuid, chain.lastSuccessUuid(), request.amount());
        cancelTx.assignRequestKey(request.requestKey());

        // 8. 저장 후 DB 채번된 id 확보
        Transaction saved = transactionRepository.save(cancelTx);

        // 9. Processing 전환 - Bank 호출 중임을 표시
        saved.markProcessing();

        log.info(
                "결제 취소 준비 완료. cancelUuid={}, originalUuid={}, amount={}",
                cancelUuid,
                original.getTransactionUuid(),
                request.amount());

        // 10. DB 트랜잭션 커밋 후 Bank 호출에 쓸 불변 스냅샷 반환
        return CancelExecutionPreparationResult.prepared(
                CancelExecutionPrepared.from(original, saved));
    }

    /**
     * bankClient를 이용해서 은행 API를 호출 할 때, 네트워크 / 인프라 문제로 인해 서버가 끊킬 경우, 해당 Transaction.status를
     * Unknown으로 바꾼다.
     */
    public PaymentCancelResponse markUnknown(String cancelTransactionUuid) {
        // 1. CANCEL 거래 재조회 - prepareCancel는 REQUIRES_NEW로, 이미 커밋되서 해당 엔티티는 detached임.
        // 새 트랜잭션으로 가져와서 markUnknown로 반영한다.
        Transaction cancelTx = getTransactionByUuid(cancelTransactionUuid);

        // 2. Unknown으로 전환 - 은행에서의 처리가 확정되어있지 않으니, FAILED로 확정 X - 나중에 복구API + 스케줄러로 재조회
        cancelTx.markUnknown();

        // 3. WARN 수준의 로그 - 관리자가 인지해야된다.
        log.warn("결제 취소 - UNKNOWN 저장. cancelUuid={}", cancelTransactionUuid);

        // 4. confirmedAt=null - 은행 확정 시각이 없음
        return toResponse(cancelTx, null);
    }

    /** Bank cancel 성공 후 CANCEL 거래를 SUCCESS로 확정한다. */
    public PaymentCancelResponse completeSuccess(
            String cancelTransactionUuid,
            String txHash,
            String bankTransactionId,
            LocalDateTime confirmedAt) {
        // 1. CANCEL 거래 조회
        Transaction transaction = getTransactionByUuid(cancelTransactionUuid);

        // 2. txHash, bankTransactionId 기록 후 SUCCESS 전환
        transaction.completeSuccessWithResponse(txHash, bankTransactionId);

        // 3. 승인번호 생성 — id는 prepareCancel 시점에 이미 채번됨
        transaction.assignApprovalNumber(makeApvNumber(transaction.getId()));

        log.info("결제 취소 완료. cancelUuid={}, txHash={}", cancelTransactionUuid, txHash);

        // 4. 응답 조립
        return toResponse(transaction, confirmedAt);
    }

    public void completeFailed(String transactionUuid) {
        Transaction transaction = getTransactionByUuid(transactionUuid);
        transaction.markFailed();
        log.warn("결제 실패 확정(FAILED). transactionUuid={}", transactionUuid);
    }

    /** 조회했지만 결과를 확정하지 못했을 때 횟수를 1 올린다. 한도에 닿으면 사람에게 알리고, 상태는 그대로 두어 조회를 계속한다. */
    public void incrementRecoveryAttempt(String cancelTransactionUuid) {
        transactionRepository.incrementReconcileAttempt(cancelTransactionUuid);

        int attempts = getTransactionByUuid(cancelTransactionUuid).getReconcileAttemptCount();
        if (attempts == RECOVERY_ALERT_ATTEMPTS) {
            log.error(
                    "[ALERT] 취소 결과를 {}번 조회해도 확정하지 못함 - 수기 확인 필요. cancelUuid={}",
                    attempts,
                    cancelTransactionUuid);
        }
    }

    /**
     * 가맹점이 이 결제에 보낸 취소를 요청 키로 찾는다.
     *
     * <p>TransactionCommandService에서 바로 조회하면 은행을 부르는 동안에도 커넥션을 놓지 않아, 이 클래스의 짧은 트랜잭션에서 조회한다.
     */
    public String getCancelUuid(
            Long merchantPartyId, String originalTransactionUuid, String requestKey) {
        return transactionRepository
                .findByRequestKey(merchantPartyId, requestKey)
                .filter(
                        cancel ->
                                originalTransactionUuid.equals(cancel.getOriginalTransactionUuid()))
                .orElseThrow(() -> new BusinessException(TransactionErrorCode.CANCEL_NOT_FOUND))
                .getTransactionUuid();
    }

    /** 이미 확정된(SUCCESS/FAILED) 취소면 그 결과를 돌려준다. */
    public Optional<PaymentCancelResponse> findSettledResult(String cancelTransactionUuid) {
        Transaction cancelTx = getTransactionByUuid(cancelTransactionUuid);

        if (cancelTx.getStatus() != TransactionStatus.SUCCESS
                && cancelTx.getStatus() != TransactionStatus.FAILED) {
            return Optional.empty();
        }
        return Optional.of(currentResponse(cancelTx));
    }

    public PaymentCancelResponse applyRecoveryResult(
            String cancelTransactionUuid, BankTransactionStatusResponse bankStatus) {
        Transaction cancelTx = getTransactionByUuid(cancelTransactionUuid);

        if (bankStatus.status() == TransactionStatus.SUCCESS) {
            validateBankSuccessRecoveryResult(bankStatus);
            cancelTx.recoverSuccess(null, String.valueOf(bankStatus.bankTransactionId()));
            cancelTx.assignApprovalNumber(makeApvNumber(cancelTx.getId()));
        }

        if (bankStatus.status() == TransactionStatus.FAILED) {
            cancelTx.recoverFailed();
        }

        // PROCESSING(은행 아직 처리 중)이면 상태를 바꾸지 않고 현재 상태(UNKNOWN/PROCESSING) 그대로 반환한다.
        // → 복구 미완. 다음 복구/sweep에서 재시도된다. (별도 분기 불필요)

        return toResponse(cancelTx, bankStatus.confirmedAt());
    }

    /**
     * 은행에 기록이 없는 취소를 처리한다. 마지막으로 상태가 바뀐 시각(은행을 부르기 직전이거나 UNKNOWN이 된 때)이 waitedSince보다 앞이면 FAILED로
     * 확정하고, 아니면 그대로 둔다.
     */
    public PaymentCancelResponse applyMissingAtBank(
            String cancelTransactionUuid, LocalDateTime waitedSince) {
        Transaction cancelTx = getTransactionByUuid(cancelTransactionUuid);

        if (cancelTx.getUpdatedAt().isBefore(waitedSince)) {
            cancelTx.recoverFailed();
        }

        return toResponse(cancelTx, null);
    }

    /** 내부 메소드 */
    private Transaction getPaymentTransactionForUpdate(Long transactionId) {
        return transactionRepository
                .findPaymentByIdForUpdate(transactionId)
                .orElseThrow(() -> new BusinessException(TransactionErrorCode.PAYMENT_NOT_FOUND));
    }

    private Transaction getTransactionByUuid(String transactionUuid) {
        return transactionRepository
                .findByTransactionUuid(transactionUuid)
                .orElseThrow(() -> new BusinessException(TransactionErrorCode.PAYMENT_NOT_FOUND));
    }

    private CancelChain getCancelChain(Transaction payment) {
        return new CancelChain(
                payment, transactionRepository.findCancels(payment.getTransactionUuid()));
    }

    private Merchant getMerchant(Long merchantPartyId) {
        return merchantRepository
                .findByParty_Id(merchantPartyId)
                .orElseThrow(() -> new BusinessException(MerchantErrorCode.MERCHANT_NOT_FOUND));
    }

    private void validateSameContent(
            Transaction cancelTx, Transaction original, BigDecimal amount) {
        if (!original.getTransactionUuid().equals(cancelTx.getOriginalTransactionUuid())
                || cancelTx.getAmount().compareTo(amount) != 0) {
            throw new BusinessException(TransactionErrorCode.IDEMPOTENCY_CONFLICT);
        }
    }

    private void validateRemaining(BigDecimal remaining, BigDecimal amount) {
        if (remaining.signum() == 0) {
            throw new BusinessException(TransactionErrorCode.PAYMENT_ALREADY_CANCELLED);
        }
        if (amount.compareTo(remaining) > 0) {
            throw new BusinessException(TransactionErrorCode.CANCEL_AMOUNT_EXCEEDED);
        }
    }

    private PaymentCancelResponse answerSameRequest(Transaction cancelTx) {
        return switch (cancelTx.getStatus()) {
            case SUCCESS, UNKNOWN -> currentResponse(cancelTx);
            case FAILED -> throw new BusinessException(TransactionErrorCode.CANCEL_ALREADY_FAILED);
            default -> throw new BusinessException(TransactionErrorCode.CANCEL_ALREADY_PROCESSING);
        };
    }

    /** DB에 남은 값으로 응답을 만든다. 은행이 확정한 시각은 저장하지 않으므로 SUCCESS가 된 시각을 넣는다. */
    private PaymentCancelResponse currentResponse(Transaction cancelTx) {
        return toResponse(
                cancelTx,
                cancelTx.getStatus() == TransactionStatus.SUCCESS ? cancelTx.getUpdatedAt() : null);
    }

    private PaymentCancelResponse toResponse(Transaction cancelTx, LocalDateTime confirmedAt) {
        CancelChain chain =
                getCancelChain(getTransactionByUuid(cancelTx.getOriginalTransactionUuid()));
        return PaymentCancelResponse.from(cancelTx, chain.remainingAmount(), confirmedAt);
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
