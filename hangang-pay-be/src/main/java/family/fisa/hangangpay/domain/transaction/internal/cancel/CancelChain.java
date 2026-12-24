package family.fisa.hangangpay.domain.transaction.internal.cancel;

import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.entity.TransactionStatus;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;

/**
 * 한 결제에 달린 취소 전부. 원본 결제는 그대로 두고 취소를 거래로 쌓으므로, 남은 금액과 다음 취소의 자리는 여기서 계산한다.
 *
 * @param payment 원본 결제 (root)
 * @param cancels 이 결제의 모든 취소, 만들어진 순서
 */
public record CancelChain(Transaction payment, List<Transaction> cancels) {

    /** 더 취소할 수 있는 금액. 성공한 취소만 뺀다. */
    public BigDecimal remainingAmount() {
        BigDecimal cancelled =
                succeeded().map(Transaction::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        return payment.getAmount().subtract(cancelled);
    }

    /** 다음 취소의 prev. 마지막으로 성공한 취소이고, 없으면 원본 결제다. */
    public String lastSuccessUuid() {
        return succeeded().reduce(payment, (previous, next) -> next).getTransactionUuid();
    }

    /** 결과가 정해지지 않은 취소가 있는지. 있으면 남은 금액도 정해지지 않는다. */
    public boolean hasUnfinished() {
        return cancels.stream()
                .map(Transaction::getStatus)
                .anyMatch(
                        status ->
                                status == TransactionStatus.PROCESSING
                                        || status == TransactionStatus.UNKNOWN);
    }

    private Stream<Transaction> succeeded() {
        return cancels.stream().filter(cancel -> cancel.getStatus() == TransactionStatus.SUCCESS);
    }
}
