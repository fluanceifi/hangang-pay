package family.fisa.hangangpay.domain.transaction.scheduler;

import family.fisa.hangangpay.domain.transaction.dto.response.PaymentExecutionResponse;
import family.fisa.hangangpay.domain.transaction.entity.Transaction;
import family.fisa.hangangpay.domain.transaction.entity.TransactionType;
import family.fisa.hangangpay.domain.transaction.repository.TransactionRepository;
import family.fisa.hangangpay.domain.transaction.service.TransactionCommandService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
public class UnknownPaymentRecoveryScheduler {

    private final TransactionRepository transactionRepository;
    private final TransactionCommandService transactionCommandService;

    /** PROCESSING이 "죽어서 미반영"으로 간주되는 임계 시간 (결제 특성상 5분) */
    private static final int PROCESSING_STALE_MINUTES = 5;

    @Scheduled(cron = "0 * * * * *")
    @SchedulerLock(name = "resolveUnknownPayments", lockAtMostFor = "5m", lockAtLeastFor = "5s")
    public void resolveUnknownPayments() {
        // UNKNOWN 전체 + 오래된 PROCESSING(원본 시도가 죽어 미반영된 건)을 함께 복구 대상으로 모은다.
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(PROCESSING_STALE_MINUTES);

        List<Transaction> targets =
                new ArrayList<>(
                        transactionRepository.findAllUnknownByType(TransactionType.PAYMENT));
        targets.addAll(
                transactionRepository.findStaleProcessingByType(
                        TransactionType.PAYMENT, threshold));

        log.info("결제 복구 스케줄러 실행: 대상 건수={}", targets.size());

        for (Transaction transaction : targets) {
            String transactionUuid = transaction.getTransactionUuid();
            Long partyId = transaction.getFromParty().getId();
            try {
                PaymentExecutionResponse response =
                        transactionCommandService.recoverPayment(partyId, transactionUuid);
                log.info(
                        "결제 복구 조회: transactionUuid={}, status={}",
                        transactionUuid,
                        response.status());
            } catch (Exception e) {
                log.warn(
                        "결제 복구 실패 (다음 실행에 재시도): transactionUuid={}, reason={}",
                        transactionUuid,
                        e.getMessage());
            }
        }
    }

    @Scheduled(cron = "0 * * * * *")
    @SchedulerLock(name = "resolveUnknownCancels", lockAtMostFor = "5m", lockAtLeastFor = "5s")
    public void resolveUnknownCancels() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(PROCESSING_STALE_MINUTES);

        // UNKNOWN 전체 + 오래된 PROCESSING CANCEL을 함께 복구 대상으로 모은다.
        List<Transaction> targets =
                new ArrayList<>(transactionRepository.findAllUnknownByType(TransactionType.CANCEL));
        targets.addAll(
                transactionRepository.findStaleProcessingByType(TransactionType.CANCEL, threshold));

        log.info("취소 복구 스케줄러 실행: 대상 건수={}", targets.size());

        for (Transaction cancelTx : targets) {
            String cancelUuid = cancelTx.getTransactionUuid();
            // CANCEL의 fromParty = 가맹점 (createCancel이 방향을 뒤집음)
            Long merchantPartyId = cancelTx.getFromParty().getId();

            try {
                // originalTransactionUuid 로 원복 PAYMENT 조회 - recoverCancel 은 원본 id를 요구
                Optional<Transaction> originalPaymentOpt =
                        transactionRepository.findByTransactionUuid(
                                cancelTx.getOriginalTransactionUuid());

                if (originalPaymentOpt.isEmpty()) {
                    // 원본 PAYMENT가 없으면 데이터 정합성 문제 — 재시도해도 해결 안 되므로 ERROR
                    log.error(
                            "취소 복구 불가: 원본 PAYMENT 없음. cancelUuid={}, originalUuid={}",
                            cancelUuid,
                            cancelTx.getOriginalTransactionUuid());
                    continue;
                }

                transactionCommandService.recoverCancel(
                        merchantPartyId, originalPaymentOpt.get().getId());

            } catch (Exception e) {
                // 개별 실패 — 전체 스케줄러를 중단하지 않고 다음 건 처리
                log.warn(
                        "취소 복구 실패 (다음 실행에 재시도): cancelUuid={}, reason={}",
                        cancelUuid,
                        e.getMessage());
            }
        }
    }
}
