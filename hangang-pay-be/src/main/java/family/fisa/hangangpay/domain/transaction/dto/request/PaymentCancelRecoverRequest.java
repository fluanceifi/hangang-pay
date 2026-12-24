package family.fisa.hangangpay.domain.transaction.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param requestKey 결과를 확인할 취소 요청의 키. 응답을 받지 못해 취소 번호를 모를 때도 확인할 수 있다
 */
public record PaymentCancelRecoverRequest(@NotBlank @Size(max = 36) String requestKey) {}
