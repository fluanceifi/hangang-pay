package family.fisa.hangangpaybank.domain.transaction.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;

public record CancelRequest(
        String transactionUuid,
        String originalTransactionUuid,
        String fromWalletAddress,
        String toWalletAddress,
        @NotNull @Positive BigDecimal amount) {}
