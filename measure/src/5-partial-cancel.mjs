// 5. 나눠서 취소해도 남은 금액을 지키기
import { randomUUID } from 'node:crypto'
import { cancel, clearLimits, inGroups, pay } from './api.mjs'
import { junit } from './junit.mjs'
import { table } from './print.mjs'
import { range, sleep, sql, start } from './servers.mjs'

const PAYMENTS = 100

export const how = [
  '10,000원 결제에 3,000원 취소 10건을 동시에 보내는 일을 100번 합니다(JUnit, 실제 MySQL).',
  '그다음 플랫폼과 은행 서버를 함께 켜고, 결제 100건에 취소를 10건씩 보내 두 서버의 기록을 맞춰 봅니다.',
]

// 10,000원 결제 100건마다 3,000원 취소 10건을 동시에 보내고, 플랫폼과 은행의 기록을 맞춰 본다
async function cancelAtOnce() {
  await start({ code: 'after', users: PAYMENTS, merchants: PAYMENTS, openInView: false })
  const payments = await inGroups(range(1, PAYMENTS), 10, (i) => pay(i, 10_000))
  const deadline = Date.now() + 300_000
  await inGroups(payments, 10, (payment) => Promise.all(range(1, 10).map(async () => {
    const key = randomUUID()
    while (Date.now() < deadline) {
      const r = await cancel(payment, 3_000, key)
      if (r.status === 429) await clearLimits('payment:rate:cancel:*')
      // 앞 취소가 처리 중이면 같은 키로 다시 보낸다
      else if (r.code === 'CANCEL_ALREADY_PROCESSING') await sleep(20 + Math.random() * 80)
      else return
    }
    throw new Error('취소 1,000건이 5분 안에 끝나지 않았습니다')
  })))
  const [result] = await sql(`
    select coalesce(sum(platform > amount or bank > amount), 0) exceeded, coalesce(sum(platform <> bank), 0) different, sum(cancels) cancels from (
      select p.amount,
        (select count(*) from be.transaction c where c.original_transaction_uuid = p.transaction_uuid and c.status = 'SUCCESS') cancels,
        (select coalesce(sum(c.amount), 0) from be.transaction c where c.original_transaction_uuid = p.transaction_uuid and c.status = 'SUCCESS') platform,
        (select coalesce(sum(l.amount), 0) from bank.wallet_ledger l where l.original_transaction_uuid = p.transaction_uuid and l.status = 'SUCCESS' and l.direction = 'CREDIT') bank
      from be.transaction p where p.transaction_type = 'PAYMENT') t`)
  return result
}

export default async function (logDir) {
  const run = (variant) => junit({
    variant, test: 'service.PaymentCancelConcurrencyTest#partialCancel_simultaneously_neverExceedsPayment', pattern: /결제 금액 초과=(\d+)/,
    show: (n) => `100번 중 ${n}번`, logDir,
  })
  table([
    ['원 결제를 잠그는 방법', '결제 금액을 넘긴 횟수'],
    ['잠그지 않음', await run('cancel-no-lock')],
    ['먼저 읽고 나중에 잠금', await run('cancel-late-lock')],
    ['처음부터 잠그며 읽음 (선택)', await run('fixed')],
  ])

  const { exceeded, different, cancels } = await cancelAtOnce()
  table([
    [`결제 ${PAYMENTS}건에 취소 ${(PAYMENTS * 10).toLocaleString()}건을 보낸 결과`, ''],
    ['결제 금액을 넘긴 결제', `${exceeded}건`],
    ['플랫폼과 은행의 남은 금액이 다른 결제', `${different}건`],
    ['성공한 취소 (한 결제에 3건씩이면 300건)', `${cancels}건`],
  ])
}
