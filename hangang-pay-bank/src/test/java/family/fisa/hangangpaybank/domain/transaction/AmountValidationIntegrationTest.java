package family.fisa.hangangpaybank.domain.transaction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import family.fisa.hangangpaybank.domain.blockchain.service.ContractCallService;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** 플랫폼이 잘못된 금액을 보내도 은행이 돈을 움직이지 않는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(BankFixture.class)
class AmountValidationIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private BankFixture fixture;

    @MockitoBean private ContractCallService contractCallService;

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
        "payment, -10000",
        "payment, 0",
        "payment,",
        "cancel, -10000",
        "cancel, 0",
        "cancel,"
    })
    @DisplayName("금액이 0보다 크지 않으면 400으로 답하고 잔액을 바꾸지 않는다")
    void rejectsNonPositiveAmount(String path, Long amount) throws Exception {
        given(contractCallService.isMerchant(any())).willReturn(true);
        String from = fixture.saveWallet(5_000);
        String to = fixture.saveWallet(5_000);
        Map<String, Object> request = new HashMap<>();
        request.put("transactionUuid", UUID.randomUUID().toString());
        request.put("originalTransactionUuid", UUID.randomUUID().toString());
        request.put("fromWalletAddress", from);
        request.put("toWalletAddress", to);
        request.put("amount", amount);

        mockMvc.perform(
                        post("/api/v1/transactions/" + path)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("COMMON_BAD_REQUEST")));

        assertThat(fixture.balance(from)).isEqualTo(5_000);
        assertThat(fixture.balance(to)).isEqualTo(5_000);
    }
}
