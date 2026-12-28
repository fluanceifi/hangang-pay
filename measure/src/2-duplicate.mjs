// 2. 같은 결제가 두 번 실행되지 않게 하기
import { randomUUID } from 'node:crypto'
import { attempt, clearLimits, execute, tally } from './api.mjs'
import { table } from './print.mjs'
import { range, sleep, sql, start } from './servers.mjs'

const PEOPLE = 100

export const how = [`${PEOPLE}명이 같은 결제를 10번씩 동시에 시도하고, 받은 결제 번호를 모두 동시에 실행합니다.`]

// 사람은 차례로 하고, 한 사람의 시도 10번과 실행은 각각 동시에 보낸다
async function measure(code) {
  await start({ code, users: PEOPLE, merchants: 1, openInView: false })
  let manyNumbers = 0
  for (const i of range(1, PEOPLE)) {
    const key = randomUUID()
    const made = await Promise.all(range(1, 10).map(() => attempt(i, 1, 1000, key)))
    const numbers = made.map((r) => r.result?.transactionUuid).filter(Boolean)
    if (new Set(numbers).size !== 1) manyNumbers++
    let done = await Promise.all(numbers.map((number) => execute(i, number)))
    // 은행으로 나가는 제한(초당 10건)에 걸려 한 건도 끝나지 않았으면 1초 뒤 다시 실행한다
    for (let n = 0; n < 5 && done.every((r) => r.status !== 200) && done.some((r) => r.status === 429); n++) {
      await sleep(1000)
      done = [await execute(i, numbers[0])]
    }
  }
  const [{ withdrawals }] = await sql("select count(*) withdrawals from bank.wallet_ledger where direction = 'DEBIT' and status = 'SUCCESS'")

  // 결제 번호 하나로 실행 10건을 동시에 보낸다
  await clearLimits('payment:rate:*')
  const { transactionUuid } = (await attempt(1, 1, 5000)).result
  const executed = await Promise.all(range(1, 10).map(() => execute(1, transactionUuid)))
  return { withdrawals, manyNumbers, executed: tally(executed.map((r) => r.status)) }
}

export default async function () {
  const before = await measure('before'), after = await measure('after')
  table([
    ['', '고치기 전', '고친 뒤'],
    [`출금된 횟수 (한 사람에 한 번이면 ${PEOPLE}건)`, `${before.withdrawals}건`, `${after.withdrawals}건`],
    ['결제 번호를 2개 이상 받은 사람', `${before.manyNumbers}명`, `${after.manyNumbers}명`],
    ['같은 번호로 동시에 실행한 10건의 답', before.executed, after.executed],
  ])
}
