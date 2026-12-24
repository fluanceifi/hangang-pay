package family.fisa.hangangpay.domain.transaction.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

public record PaymentIntentCreateRequest(
        @NotNull Long merchantPartyId,
        @NotNull @Positive BigDecimal amount,
        @Size(max = 100) String itemName) {}
