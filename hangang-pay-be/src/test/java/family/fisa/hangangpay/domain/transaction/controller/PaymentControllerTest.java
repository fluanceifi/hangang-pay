package family.fisa.hangangpay.domain.transaction.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import family.fisa.hangangpay.domain.transaction.service.TransactionCommandService;
import family.fisa.hangangpay.global.exception.handler.GlobalExceptionHandler;
import family.fisa.hangangpay.global.session.SessionAttributeNames;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(PaymentController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(GlobalExceptionHandler.class)
class PaymentControllerTest {

    @Autowired private MockMvc mockMvc;

    @MockitoBean private TransactionCommandService transactionCommandService;

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "{\"merchantPartyId\": 2, \"amount\": -10000, \"requestKey\": \"key-1\"}",
                "{\"merchantPartyId\": 2, \"amount\": 0, \"requestKey\": \"key-1\"}",
                "{\"merchantPartyId\": 2, \"requestKey\": \"key-1\"}",
                "{\"amount\": 10000, \"requestKey\": \"key-1\"}",
                "{\"merchantPartyId\": 2, \"amount\": 10000}",
                "{\"merchantPartyId\": 2, \"amount\": 10000, \"requestKey\": \" \"}"
            })
    @DisplayName("금액이 0보다 크지 않거나 가맹점, 요청 키가 없으면 결제를 만들지 않고 400으로 답한다")
    void createPaymentIntent_rejectsInvalidRequest(String body) throws Exception {
        mockMvc.perform(
                        post("/api/v1/payment/intents")
                                .sessionAttr(SessionAttributeNames.PARTY_ID, 1L)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON_VALIDATION_FAILED"));

        verifyNoInteractions(transactionCommandService);
    }
}
