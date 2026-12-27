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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 플랫폼이 답을 받지 못해 같은 번호로 다시 보냈을 때, 은행이 실제로 어떤 HTTP 응답을 주는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(BankFixture.class)
class PaymentRetryIntegrationTest {

    private static final long AMOUNT = 10_000;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private BankFixture fixture;

    @MockitoBean private ContractCallService contractCallService;

    @AfterEach
    void tearDown() {
        fixture.deleteAll();
    }

    @Test
    @DisplayName("결제: 잔액이 부족해 실패한 번호를 다시 보내면 422로 답한다")
    void payment_retryAfterRefusal_answersAlreadyFailed() throws Exception {
        given(contractCallService.isMerchant(any())).willReturn(true);
        PaymentRequest request = payment(fixture.saveWallet(0), fixture.saveWallet(0));

        send("payment", request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("TRANSACTION_INSUFFICIENT_BALANCE")));
        send("payment", request)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code", is("TRANSACTION_ALREADY_FAILED")));
    }

    @Test
    @DisplayName("취소: 잔액이 부족해 실패한 번호를 다시 보내면 422로 답한다")
    void cancel_retryAfterRefusal_answersAlreadyFailed() throws Exception {
        given(contractCallService.isMerchant(any())).willReturn(true);
        CancelRequest request =
                new CancelRequest(
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString(),
                        fixture.saveWallet(0),
                        fixture.saveWallet(0),
                        BigDecimal.valueOf(AMOUNT));

        send("cancel", request)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is("TRANSACTION_INSUFFICIENT_BALANCE")));
        send("cancel", request)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code", is("TRANSACTION_ALREADY_FAILED")));
    }

    @ParameterizedTest(name = "잔액 {0}원")
    @ValueSource(longs = {AMOUNT, 5 * AMOUNT})
    @DisplayName("결제: 같은 번호 두 개가 겹치면 한 번만 출금하고, 나머지에는 거절(4xx)로 답하지 않는다")
    void payment_overlappingRetry_movesMoneyOnceAndNeverAnswersRefusal(long balance)
            throws Exception {
        // 두 요청 모두 '처리한 적 없는 번호'임을 확인한 뒤에 출금으로 넘어가게 맞춘다
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        given(contractCallService.isMerchant(any()))
                .willAnswer(
                        invocation -> {
                            bothChecked.await(5, TimeUnit.SECONDS);
                            return true;
                        });
        String from = fixture.saveWallet(balance);
        PaymentRequest request = payment(from, fixture.saveWallet(0));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Integer> first = pool.submit(() -> statusOf("payment", request));
        Future<Integer> second = pool.submit(() -> statusOf("payment", request));
        List<Integer> statuses = List.of(first.get(), second.get());
        pool.shutdown();

        assertThat(statuses).containsOnlyOnce(200);
        assertThat(statuses).noneMatch(status -> status >= 400 && status < 500 && status != 409);
        assertThat(fixture.balance(from)).isEqualTo(balance - AMOUNT);
    }

    private PaymentRequest payment(String from, String to) {
        return new PaymentRequest(
                UUID.randomUUID().toString(), from, to, BigDecimal.valueOf(AMOUNT));
    }

    private ResultActions send(String path, Object request) throws Exception {
        return mockMvc.perform(
                post("/api/v1/transactions/" + path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)));
    }

    private int statusOf(String path, Object request) throws Exception {
        return send(path, request).andReturn().getResponse().getStatus();
    }
}
