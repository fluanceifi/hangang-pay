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
import family.fisa.hangangpaybank.domain.transaction.dto.request.CancelRequest;
import family.fisa.hangangpaybank.domain.transaction.dto.request.PaymentRequest;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 플랫폼이 남은 금액을 잘못 계산해 보내도, 은행이 결제한 금액보다 많이 돌려주지 않는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(BankFixture.class)
class CancelAmountIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private BankFixture fixture;

    @MockitoBean private ContractCallService contractCallService;

    private String user;
    private String merchant;
    private String payment;

    /** 50,000원을 가진 가맹점에 사용자가 10,000원을 결제한 상태로 시작한다. */
    @BeforeEach
    void setUp() throws Exception {
        given(contractCallService.isMerchant(any())).willReturn(true);
        user = fixture.saveWallet(10_000);
        merchant = fixture.saveWallet(50_000);
        payment = pay(user, merchant, 10_000);
    }

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    @Test
    @DisplayName("나눠 취소한 금액의 합이 결제 금액과 같아질 때까지 돌려준다")
    void cancel_withinPayment_returnsMoney() throws Exception {
        cancel(payment, 3_000).andExpect(status().isOk());
        cancel(payment, 7_000).andExpect(status().isOk());

        assertBalances(10_000, 50_000);
    }

    @Test
    @DisplayName("이미 취소한 금액과 합쳐 결제 금액을 넘으면 거절하고 돈을 움직이지 않는다")
    void cancel_overPayment_isRefused() throws Exception {
        cancel(payment, 3_000).andExpect(status().isOk());

        cancel(payment, 7_001)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("CANCEL_AMOUNT_EXCEEDED")));

        assertBalances(3_000, 57_000);
    }

    @Test
    @DisplayName("실패한 취소는 취소한 금액에 넣지 않는다")
    void cancel_afterFailure_doesNotCountFailed() throws Exception {
        String other = fixture.saveWallet(0);
        pay(merchant, other, 55_000);
        cancel(payment, 10_000)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("TRANSACTION_INSUFFICIENT_BALANCE")));

        pay(other, merchant, 55_000);
        cancel(payment, 10_000).andExpect(status().isOk());

        assertBalances(10_000, 50_000);
    }

    @Test
    @DisplayName("같은 번호의 취소를 다시 보내면 돈을 또 움직이지 않고 처음 결과로 답한다")
    void cancel_sameNumberAgain_returnsMoneyOnce() throws Exception {
        CancelRequest request = cancelRequest(payment, 10_000);

        send("cancel", request).andExpect(status().isOk());
        send("cancel", request)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status", is("SUCCESS")));

        assertBalances(10_000, 50_000);
    }

    @Test
    @DisplayName("없는 결제이거나 다른 사람의 결제, 결제가 아닌 거래를 취소하려 하면 거절한다")
    void cancel_unknownPayment_isRefused() throws Exception {
        String othersPayment = pay(fixture.saveWallet(10_000), merchant, 10_000);
        CancelRequest cancel = cancelRequest(payment, 1_000);
        send("cancel", cancel).andExpect(status().isOk());

        assertPaymentNotFound(UUID.randomUUID().toString());
        assertPaymentNotFound(othersPayment);
        assertPaymentNotFound(cancel.transactionUuid());

        assertBalances(1_000, 69_000);
    }

    private void assertPaymentNotFound(String originalUuid) throws Exception {
        cancel(originalUuid, 1_000)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code", is("ORIGINAL_PAYMENT_NOT_FOUND")));
    }

    private void assertBalances(long userBalance, long merchantBalance) {
        assertThat(fixture.balance(user)).isEqualTo(userBalance);
        assertThat(fixture.balance(merchant)).isEqualTo(merchantBalance);
    }

    private String pay(String from, String to, long amount) throws Exception {
        String uuid = UUID.randomUUID().toString();
        send("payment", new PaymentRequest(uuid, from, to, BigDecimal.valueOf(amount)))
                .andExpect(status().isOk());
        return uuid;
    }

    private ResultActions cancel(String originalUuid, long amount) throws Exception {
        return send("cancel", cancelRequest(originalUuid, amount));
    }

    private CancelRequest cancelRequest(String originalUuid, long amount) {
        return new CancelRequest(
                UUID.randomUUID().toString(),
                originalUuid,
                merchant,
                user,
                BigDecimal.valueOf(amount));
    }

    private ResultActions send(String path, Object request) throws Exception {
        return mockMvc.perform(
                post("/api/v1/transactions/" + path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)));
    }
}
