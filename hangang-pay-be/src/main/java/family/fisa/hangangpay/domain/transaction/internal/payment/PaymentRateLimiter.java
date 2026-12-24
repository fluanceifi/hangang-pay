package family.fisa.hangangpay.domain.transaction.internal.payment;

public interface PaymentRateLimiter {
    void checkIntentRateLimit(Long partyId, Long merchantPartyId);

    void checkExecutionRateLimit(Long partyId, String transactionUuid);

    void checkRecoveryRateLimit(Long partyId, String transactionUuid);

    void checkCancelRateLimit(Long merchantPartyId);

    void checkBankOutboundRateLimit();
}
