package family.fisa.hangangpay.client.bank.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class BankClientConfig {

    @Value("${bank.base-url}")
    private String bankBaseUrl;

    @Value("${bank.payment.connect-timeout:2s}")
    private Duration paymentConnectTimeout;

    @Value("${bank.payment.read-timeout:5s}")
    private Duration paymentReadTimeout;

    @Bean
    public RestClient bankRestClient() {
        // 1. bank 서버와 통신할 RestClient 생성. requestId를 헤더로 전파해 로그를 묶는다.
        return RestClient.builder()
                .baseUrl(bankBaseUrl)
                .requestInterceptor(new RequestIdPropagationInterceptor())
                .build();
    }

    /**
     * 결제, 취소, 상태 조회용 RestClient. 블록체인 확정을 기다리지 않는 호출이라 제한 시간을 짧게 둔다.
     *
     * <p>결제는 한 번 더 보내므로, 두 번 모두 시간을 다 써도 Redis 잠금(30초)이 풀리기 전에 끝나야 한다.
     */
    @Bean
    public RestClient bankPaymentRestClient() {
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(paymentConnectTimeout).build());
        requestFactory.setReadTimeout(paymentReadTimeout);

        return RestClient.builder()
                .baseUrl(bankBaseUrl)
                .requestFactory(requestFactory)
                .requestInterceptor(new RequestIdPropagationInterceptor())
                .build();
    }
}
