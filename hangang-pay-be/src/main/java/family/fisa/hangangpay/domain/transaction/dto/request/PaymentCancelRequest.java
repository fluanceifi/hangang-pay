package family.fisa.hangangpay.domain.transaction.dto.request;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;

/**
 * @param amount 취소할 금액. 결제 금액의 일부여도 된다. 저장할 때 반올림되지 않도록 DB와 같은 소수 둘째 자리까지만 받는다
 * @param requestKey 취소 화면이 만든 키. 같은 요청이 다시 왔는지 알아보는 데만 쓰고, 취소 번호(transactionUuid)는 서버가 만든다
 */
public record PaymentCancelRequest(
        @NotBlank(message = "결제 비밀번호를 입력해주세요.") String paymentPin,
        @NotNull @Positive @Digits(integer = 16, fraction = 2) BigDecimal amount,
        @NotBlank @Size(max = 36) String requestKey) {}
