import { useEffect, useState } from 'react'
import { useLocation, useNavigate, useParams } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ApiError } from '@/api/client'
import { ApiErrorCode, apiErrorMessages } from '@/api/errorCodes'
import {
  cancelMerchantPayment,
  fetchMerchantPaymentDetail,
  recoverMerchantCancel,
  type PaymentCancelResult,
} from '@/api/merchant'
import { Store } from 'lucide-react'
import {
  AmountInput,
  BackTitleHeader,
  Button,
  EmptyState,
  NumberPad,
  PageHeader,
  PinEntry,
  ProcessingView,
  RetryState,
  Toast,
} from '@/components/common'
import { appendAmountDigit, formatDateTime, formatWon, removeAmountDigit } from '@/lib/format'
import { resolveBackDestination } from '@/lib/navigation'
import { createUuid } from '@/lib/uuid'

const PIN_LENGTH = 6

type Step = 'detail' | 'amount' | 'pin' | 'processing' | 'unknown'

// 오류를 받았지만 취소가 됐는지는 알 수 없는 경우. CANCEL_FAILED만 5xx 중에서 실패가 확정된 응답이다.
function isResultUnknown(err: unknown) {
  return (
    err instanceof ApiError &&
    (err.status === 0 || (err.status >= 500 && err.code !== ApiErrorCode.CANCEL_FAILED))
  )
}

// 실패로 끝난 취소의 키는 다시 쓸 수 없다. 나머지 오류는 같은 키로 다시 보내도 된다.
function isCancelFailed(err: unknown) {
  return (
    err instanceof ApiError &&
    (err.code === ApiErrorCode.CANCEL_FAILED ||
      err.code === ApiErrorCode.CANCEL_ALREADY_FAILED ||
      err.code === ApiErrorCode.CANCEL_AMOUNT_EXCEEDED)
  )
}

export function MerchantPaymentDetailPage() {
  const navigate = useNavigate()
  const location = useLocation()
  const queryClient = useQueryClient()
  const backPath = resolveBackDestination(location.pathname, location.state)
  const { transactionId: rawId } = useParams<{ transactionId: string }>()
  const transactionId = Number(rawId)
  const isValidId = Number.isInteger(transactionId) && transactionId >= 1

  const [step, setStep] = useState<Step>('detail')
  // 금액 화면에서 누른 숫자. 누르기 전에는 직전에 취소하려던 금액이나 남은 금액 전부를 보여 준다.
  const [typedAmount, setTypedAmount] = useState<number | null>(null)
  // 보내려는 취소. 연결이 끊겨 다시 취소해도 같은 취소로 알아보도록 금액이 그대로면 키도 그대로 둔다.
  const [attempt, setAttempt] = useState<{ amount: number; requestKey: string } | null>(null)
  const [pin, setPin] = useState('')
  const [toast, setToast] = useState<string | null>(null)

  const detailQuery = useQuery({
    queryKey: ['merchant', 'payment', transactionId],
    queryFn: () => fetchMerchantPaymentDetail(transactionId),
    enabled: isValidId,
    retry: false,
  })

  const detail = detailQuery.data?.detail
  const cancellable = detail?.cancellableAmount ?? 0
  const amount = typedAmount ?? attempt?.amount ?? cancellable

  // 취소되면 남은 금액과 함께 내역, 매출, 출금 가능 금액도 바뀐다.
  const goComplete = (res: PaymentCancelResult) => {
    void queryClient.invalidateQueries({ queryKey: ['merchant'] })
    navigate('/merchant/payments/cancel/complete', {
      replace: true,
      state: {
        amount: res.amount,
        remainingAmount: res.remainingAmount,
        approvalNumber: res.approvalNumber,
        confirmedAt: res.confirmedAt,
      },
    })
  }

  // 취소되지 않음 → 토스트 후 상세 복귀. 남은 금액이 바뀌었을 수 있어 다시 조회한다.
  const backToDetail = (message: string) => {
    setToast(message)
    setStep('detail')
    void detailQuery.refetch()
  }

  const renewKey = () => setAttempt((prev) => prev && { ...prev, requestKey: createUuid() })

  const cancelMutation = useMutation({
    mutationFn: (body: { paymentPin: string; amount: number; requestKey: string }) =>
      cancelMerchantPayment(transactionId, body),
    onSuccess: (res) => {
      if (res.status === 'SUCCESS') {
        goComplete(res)
      } else {
        // 미확정(UNKNOWN/PROCESSING): 재시도(복구) 단계로 전환
        setPin('')
        setStep('unknown')
      }
    },
    onError: (err) => {
      setPin('')
      if (isResultUnknown(err)) {
        setStep('unknown')
        return
      }
      if (isCancelFailed(err)) renewKey()
      backToDetail(err instanceof ApiError ? err.message : '결제를 취소하지 못했습니다.')
    },
  })

  // UNKNOWN 취소 건을 Bank 상태 조회로 수렴 — recover API 호출
  const recoverMutation = useMutation({
    mutationFn: (requestKey: string) => recoverMerchantCancel(transactionId, requestKey),
    onSuccess: (res) => {
      if (res.status === 'SUCCESS') {
        goComplete(res)
      } else if (res.status === 'FAILED') {
        // 실패로 확정 → 토스트 후 상세 복귀
        renewKey()
        backToDetail('취소가 실패로 확정되었습니다.')
      }
      // 그 외(UNKNOWN/PROCESSING): unknown 단계 유지
    },
    onError: (err) => {
      // 서버에 저장된 취소가 없다. 늦게 도착한 요청과 겹쳐도 한 번만 취소되도록 키는 그대로 둔다.
      if (err instanceof ApiError && err.code === ApiErrorCode.CANCEL_NOT_FOUND) {
        backToDetail(apiErrorMessages[err.code])
      }
      // 그 외(은행 서버 응답 없음 등): unknown 단계 유지
    },
  })

  // 토스트 자동 소멸
  useEffect(() => {
    if (!toast) return
    const t = setTimeout(() => setToast(null), 2500)
    return () => clearTimeout(t)
  }, [toast])

  const confirmAmount = () => {
    if (attempt?.amount !== amount) setAttempt({ amount, requestKey: createUuid() })
    setPin('')
    setStep('pin')
  }

  // PIN 입력이 6자리에 도달하면 취소 요청 — effect 내 setState를 피하려 이벤트 핸들러에서 직접 트리거
  const submitPin = (value: string) => {
    const next = value.slice(0, PIN_LENGTH)
    setPin(next)
    if (attempt && next.length === PIN_LENGTH && !cancelMutation.isPending) {
      setStep('processing')
      cancelMutation.mutate({ paymentPin: next, ...attempt })
    }
  }

  if (!isValidId) {
    return (
      <div className="flex h-full flex-col">
        <BackTitleHeader title="결제 상세" onBack={() => navigate('/merchant/payments')} />
        <EmptyState message="잘못된 결제 정보입니다." />
      </div>
    )
  }

  // 취소 처리중 (recover 대기 포함)
  if (step === 'processing' || recoverMutation.isPending) {
    return (
      <ProcessingView
        title={recoverMutation.isPending ? '취소 상태를 확인하고 있어요' : '결제를 취소하고 있어요'}
        amount={amount}
      />
    )
  }

  // 취소 미확정(UNKNOWN) → 재시도(복구) 화면
  if (step === 'unknown') {
    return (
      <RetryState
        title="취소 상태를 확인 중이에요"
        description={
          '네트워크 지연으로 취소 결과가 아직 확정되지 않았어요.\n다시 확인해 취소 상태를 조회해 주세요.\n같은 취소가 중복 처리되지는 않습니다.'
        }
        primaryText="다시 확인"
        onPrimary={() => attempt && recoverMutation.mutate(attempt.requestKey)}
        secondaryText="닫기"
        onSecondary={() => setStep('detail')}
      />
    )
  }

  // 취소할 금액 입력
  if (step === 'amount') {
    const isOver = amount > cancellable
    return (
      <div className="flex h-full flex-col bg-background">
        <BackTitleHeader title="취소할 금액" onBack={() => setStep('detail')} />

        <main className="flex min-h-0 flex-1 flex-col justify-center gap-3">
          <AmountInput
            value={amount}
            active
            error={isOver ? `${formatWon(cancellable)}까지 취소할 수 있어요.` : undefined}
          />
          {!isOver && (
            <p className="text-right text-sm text-muted-foreground">
              {amount === cancellable
                ? '남은 금액을 모두 취소해요.'
                : `취소하면 ${formatWon(cancellable - amount)}이 남아요.`}
            </p>
          )}
        </main>

        <NumberPad
          onDigit={(digit) => setTypedAmount(appendAmountDigit(typedAmount ?? 0, digit))}
          onBackspace={() => setTypedAmount(removeAmountDigit(amount))}
          onClear={() => setTypedAmount(0)}
        />
        <footer className="shrink-0 pt-3 pb-[calc(env(safe-area-inset-bottom)+0.25rem)]">
          <Button
            variant="danger"
            size="lg"
            disabled={amount === 0 || isOver}
            onClick={confirmAmount}
          >
            {formatWon(amount)} 취소하기
          </Button>
        </footer>
      </div>
    )
  }

  // PIN 입력
  if (step === 'pin') {
    return (
      <div className="flex h-full flex-col">
        <PageHeader
          title="PIN번호 입력"
          rightAction={
            <button
              type="button"
              onClick={() => {
                setPin('')
                setStep('detail')
              }}
              className="text-sm font-medium text-muted-foreground"
            >
              취소
            </button>
          }
        />
        <PinEntry pin={pin} length={PIN_LENGTH} onChange={submitPin} />
      </div>
    )
  }

  // 결제 상세 (기본)
  const canCancel = detail?.transactionType === 'PAYMENT' && detail?.cancelAvailable === true
  const hasCancelled =
    detail?.transactionType === 'PAYMENT' &&
    detail.paymentStatus === 'SUCCESS' &&
    cancellable < detail.amount

  return (
    <div className="flex h-full flex-col bg-background">
      <BackTitleHeader title="결제 상세" onBack={() => navigate(backPath, { replace: true })} />

      <main className="flex min-h-0 flex-1 flex-col gap-3 overflow-y-auto pb-4 pt-5">
        {detailQuery.isLoading && (
          <div aria-hidden className="h-40 animate-pulse rounded-2xl bg-muted/40" />
        )}
        {detailQuery.error && <EmptyState message="결제 정보를 불러올 수 없습니다." />}

        {detail && (
          <section className="rounded-2xl border border-border bg-card px-5 py-5 shadow-sm">
            <div className="flex min-h-18 items-center gap-3">
              <div className="flex h-12 w-12 shrink-0 items-center justify-center rounded-xl bg-muted">
                <Store size={24} className="text-muted-foreground" />
              </div>
              <div className="min-w-0 flex-1">
                <p className="text-[16px] font-semibold leading-none text-foreground">
                  {detail.payerName}
                </p>
              </div>
              <div className="shrink-0 text-right">
                <p className="text-xs text-muted-foreground">결제 금액</p>
                <p className="mt-1.5 text-[24px] font-bold leading-none text-foreground">
                  {formatWon(detail.amount)}
                </p>
              </div>
            </div>

            <div className="mt-4 border-t border-border/70 pt-2">
              {[
                { label: '승인번호', value: detail.approvalNumber },
                { label: '결제수단', value: '한강사랑상품권' },
                { label: '결제일시', value: formatDateTime(detail.createdAt) },
                ...(hasCancelled
                  ? [
                      { label: '취소한 금액', value: formatWon(detail.amount - cancellable) },
                      { label: '남은 금액', value: formatWon(cancellable) },
                    ]
                  : []),
              ].map((row, index) => (
                <div
                  key={row.label}
                  className={[
                    'flex items-center justify-between gap-4 py-6',
                    index !== 0 ? 'border-t border-border/70' : '',
                  ].join(' ')}
                >
                  <span className="text-[13px] font-medium text-muted-foreground">{row.label}</span>
                  <span className="text-right text-[14px] font-semibold text-foreground">
                    {row.value}
                  </span>
                </div>
              ))}
            </div>
          </section>
        )}
      </main>

      {canCancel && (
        <footer className="shrink-0 bg-background pt-3 pb-[calc(env(safe-area-inset-bottom)+0.25rem)]">
          <Button
            variant="danger"
            size="lg"
            onClick={() => {
              setTypedAmount(null)
              setStep('amount')
            }}
          >
            결제 취소하기
          </Button>
        </footer>
      )}

      <Toast open={!!toast} message={toast ?? ''} variant="error" />
    </div>
  )
}
