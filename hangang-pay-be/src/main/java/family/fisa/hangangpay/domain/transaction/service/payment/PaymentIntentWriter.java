package family.fisa.hangangpay.domain.transaction.service.payment;

import family.fisa.hangangpay.domain.merchant.code.MerchantErrorCode;
import family.fisa.hangangpay.domain.merchant.entity.Merchant;
import family.fisa.hangangpay.domain.merchant.repository.MerchantRepository;
import family.fisa.hangangpay.domain.party.entity.Party;
import family.fisa.hangangpay.domain.party.repository.PartyRepository;
import family.fisa.hangangpay.domain.transaction.code.TransactionErrorCode;
import family.fisa.hangangpay.domain.transaction.dto.request.PaymentIntentCreateRequest;
import family.fisa.hangangpay.domain.transaction.dto.response.PaymentIntentResponse;
import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.repository.TransactionRepository;
import family.fisa.hangangpay.domain.wallet.code.error.WalletErrorCode;
import family.fisa.hangangpay.domain.wallet.entity.Wallet;
import family.fisa.hangangpay.domain.wallet.repository.WalletRepository;
import family.fisa.hangangpay.global.code.error.GeneralErrorCode;
import family.fisa.hangangpay.global.exception.BusinessException;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 결제 의도(PENDING)를 찾거나 저장한다. */
@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class PaymentIntentWriter {

    private static final long PAYMENT_INTENT_TTL_MINUTES = 10L;

    private final TransactionRepository transactionRepository;
    private final PartyRepository partyRepository;
    private final MerchantRepository merchantRepository;
    private final WalletRepository walletRepository;

    /**
     * 같은 결제가 이미 있으면 그 결제를 돌려주고, 없으면 새로 저장한다.
     *
     * <p>같은 키의 요청이 동시에 오면 모두 "없음"을 보고 저장하려 하지만, 유일 키 때문에 하나만 저장되고 나머지는
     * DataIntegrityViolationException으로 끝난다.
     */
    public PaymentIntentResponse findOrCreate(Long partyId, PaymentIntentCreateRequest request) {
        Merchant merchant = getMerchant(request.merchantPartyId());

        // 1. 같은 키로 이미 저장한 결제. 끝난 결제여도 같은 요청이므로 그대로 돌려준다.
        Optional<Transaction> sameRequest =
                transactionRepository.findByRequestKey(partyId, request.requestKey());
        if (sameRequest.isPresent()) {
            validateSameContent(sameRequest.get(), request);
            return toResponse(sameRequest.get(), merchant);
        }

        // 2. 결제창을 새로 열어 키는 다르지만, 끝나지 않은 같은 결제. 결과를 모르는 결제를 두고 또 결제하지 않게 한다.
        Optional<Transaction> unfinished =
                transactionRepository.findUnfinishedPayment(
                        partyId,
                        request.merchantPartyId(),
                        request.amount(),
                        LocalDateTime.now().minusMinutes(PAYMENT_INTENT_TTL_MINUTES));
        if (unfinished.isPresent()) {
            return toResponse(unfinished.get(), merchant);
        }

        // 3. 새 결제. 결제 번호는 서버가 만든다.
        Transaction transaction =
                Transaction.forPayment(
                        UUID.randomUUID().toString(),
                        getParty(partyId),
                        merchant.getParty(),
                        getWallet(partyId),
                        getWallet(request.merchantPartyId()),
                        request.amount(),
                        null,
                        request.itemName());
        transaction.assignRequestKey(request.requestKey());

        return toResponse(transactionRepository.save(transaction), merchant);
    }

    /** 내부 메소드 */
    private void validateSameContent(Transaction transaction, PaymentIntentCreateRequest request) {
        if (!transaction.getToParty().getId().equals(request.merchantPartyId())
                || transaction.getAmount().compareTo(request.amount()) != 0) {
            throw new BusinessException(TransactionErrorCode.IDEMPOTENCY_CONFLICT);
        }
    }

    private PaymentIntentResponse toResponse(Transaction transaction, Merchant merchant) {
        LocalDateTime expiresAt =
                transaction.getCreatedAt().plusMinutes(PAYMENT_INTENT_TTL_MINUTES);
        return PaymentIntentResponse.from(transaction, merchant, expiresAt);
    }

    private Party getParty(Long partyId) {
        return partyRepository
                .findById(partyId)
                .orElseThrow(() -> new BusinessException(GeneralErrorCode.COMMON_NOT_FOUND));
    }

    private Merchant getMerchant(Long merchantPartyId) {
        return merchantRepository
                .findByParty_Id(merchantPartyId)
                .orElseThrow(() -> new BusinessException(MerchantErrorCode.MERCHANT_NOT_FOUND));
    }

    private Wallet getWallet(Long partyId) {
        return walletRepository
                .findByParty_Id(partyId)
                .orElseThrow(() -> new BusinessException(WalletErrorCode.WALLET_NOT_FOUND));
    }
}
