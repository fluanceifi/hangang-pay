package family.fisa.hangangpay.domain.transaction.internal.cancel;

import family.fisa.hangangpay.domain.transaction.dto.response.PaymentCancelResponse;

public record CancelExecutionPreparationResult(
        CancelExecutionPrepared prepared, PaymentCancelResponse responseSnapshot) {

    public static CancelExecutionPreparationResult prepared(CancelExecutionPrepared prepared) {
        return new CancelExecutionPreparationResult(prepared, null);
    }

    public static CancelExecutionPreparationResult snapshot(PaymentCancelResponse snapshot) {
        return new CancelExecutionPreparationResult(null, snapshot);
    }

    public boolean hasSnapshot() {
        return responseSnapshot != null;
    }
}
