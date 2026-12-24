package family.fisa.hangangpay.domain.transaction.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record BankErrorBody(String code, String message) {}
