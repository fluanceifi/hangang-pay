package family.fisa.hangangpay.domain.transaction.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * @param requestKey 결제창이 만든 키. 같은 요청이 다시 왔는지 알아보는 데만 쓰고, 결제 번호(transactionUuid)는 서버가 만든다
 */
public record PaymentIntentCreateRequest(
        @NotNull Long merchantPartyId,
        @NotNull @Positive BigDecimal amount,
        @Size(max = 100) String itemName,
        @NotBlank @Size(max = 36) String requestKey) {}
