// 3. 버려진 결제를 안전하게 만료시키기
import { junit } from './junit.mjs'
import { table } from './print.mjs'

export const how = [
  '실제 MySQL에서 만료 배치와 결제 실행을 1,000번 겹칩니다(JUnit).',
  '이미 만료된 결제가 은행으로 나가면 어긋난 것으로 셉니다.',
]

export default async function (logDir) {
  const run = (variant) => junit({
    variant, test: 'scheduler.PaymentExpiryConcurrencyTest#expireAndExecute_neverBothWin', pattern: /어긋남=(\d+)/, show: (n) => `${n}건`, logDir,
  })
  table([
    ['"PENDING일 때만 바꾼다"는 조건', '만료됐는데 은행으로 나간 결제'],
    ['만료 쪽에만 있음', await run('expiry-one-side')],
    ['만료와 실행 양쪽에 있음 (선택)', await run('fixed')],
  ])
}
