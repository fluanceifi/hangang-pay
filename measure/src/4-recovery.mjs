// 4. 답을 받지 못한 결제를 끝까지 확정하기
import http from 'node:http'
import { attempt, execute, inGroups, tally } from './api.mjs'
import { say, step, table } from './print.mjs'
import { PORT, kill, merchantWallet, pool, range, redis, run, sleep, sql, start, userWallet } from './servers.mjs'

const GROUPS = [
  { when: '플랫폼, 요청이 은행에 닿기 전', people: range(1, 20) },
  { when: '플랫폼, 은행이 처리하는 중', people: range(21, 40) },
  { when: '플랫폼, 은행이 답하기 직전', people: range(41, 60) },
  { when: '은행, 처리하는 중', people: range(61, 80) },
  { when: '은행, 답하기 직전', people: range(81, 100) },
]

export const how = [
  '결제 100건이 서로 다른 단계에 있을 때 은행이나 플랫폼 서버를 강제로 끄고(kill -9) 다시 켭니다.',
  '복구 작업이 끝난 뒤, 결제마다 은행에서 출금됐는지와 플랫폼에 남은 상태를 맞춰 봅니다.',
]

// 플랫폼과 은행 사이에 서서 정해 둔 사람의 결제 요청을 붙잡는다.
// before: 은행에 넘기지 않고 붙잡는다. after: 은행이 처리를 마친 뒤 그 답을 붙잡는다.
let plan = { before: [], after: [] }
let sent = new Set()
const held = new Map()
const heldCount = (when) => [...held.values()].filter((x) => x === when).length
function hold(req, when) {
  held.set(req.socket, when)
  req.socket.on('close', () => held.delete(req.socket))
}
const middle = http.createServer((req, res) => {
  const chunks = []
  req.on('data', (c) => chunks.push(c)).on('end', () => {
    const body = Buffer.concat(chunks)
    const payer = req.url.endsWith('/transactions/payment') ? JSON.parse(body).fromWalletAddress : null
    const planned = (when) => plan[when].some((i) => userWallet(i) === payer)
    if (planned('before')) return hold(req, 'before')
    if (payer) sent.add(payer)
    http.request({ host: '127.0.0.1', port: PORT.bank, path: req.url, method: req.method, headers: req.headers }, (answer) => {
      if (planned('after')) return answer.resume().on('end', () => hold(req, 'after'))
      res.writeHead(answer.statusCode, answer.headers)
      answer.pipe(res)
    }).on('error', () => res.destroy()).end(body)
  })
})

async function until(what, ready) {
  for (let k = 0; k < 200; k++) {
    if (await ready()) return
    await sleep(100)
  }
  throw new Error(`시험을 준비하지 못했습니다: ${what}`)
}

// 은행이 처리하는 도중에 멈추도록, 은행 DB에서 그 사람들이 낼 가맹점의 지갑을 먼저 잠근다
async function lockWallets(people) {
  const connection = await pool.getConnection()
  await connection.beginTransaction()
  await connection.query('select id from bank.bank_wallet where wallet_address in (?) for update', [people.map(merchantWallet)])
  return async () => { await connection.rollback(); connection.release() }
}
// 20건이 모두 은행에 도착했고, 은행이 가진 커넥션 10개가 모두 잠긴 지갑을 기다린다
const bankIsBusyWith = (people) => async () => people.every((i) => sent.has(userWallet(i)))
  && (await sql("select count(*) n from information_schema.innodb_trx where trx_state = 'LOCK WAIT'"))[0].n >= 10

// 1분마다 도는 복구 작업이 시험 중간에 끼어들지 않도록, 1분이 얼마 남지 않았으면 다음 1분을 기다린다
async function waitForQuietMinute() {
  const left = 60_000 - Date.now() % 60_000
  if (left < 15_000) await sleep(left + 2_500)
}

async function measure(code, name) {
  await start({ code, users: 100, merchants: 100, bankPort: PORT.proxy, openInView: false })
  sent = new Set()
  const number = {}
  await inGroups(range(1, 100), 20, async (i) => { number[i] = (await attempt(i, i, 1_000)).result.transactionUuid })
  // 은행으로 나가는 제한(초당 10건)을 풀고 20건을 한꺼번에 실행한다
  const executeAll = async ({ people }) => {
    await redis.del('payment:rate:bank-outbound')
    return people.map((i) => execute(i, number[i]).catch(() => null))
  }
  const [toBank, inBank, answering, inBank2, answering2] = GROUPS

  // 1. 은행을 끈다
  await waitForQuietMinute()
  plan = { before: [], after: answering2.people }
  const first = await executeAll(answering2)
  await until('은행이 답하기 직전 20건', () => heldCount('after') === 20)
  let unlock = await lockWallets(inBank2.people)
  first.push(...await executeAll(inBank2))
  await until('은행이 처리하는 중 20건', bankIsBusyWith(inBank2.people))
  await kill('bank', 'SIGKILL')
  step(`${name}   결제 40건을 처리하는 도중에 은행을 강제로 끔`)
  for (const socket of held.keys()) socket.destroy()
  await unlock()
  await Promise.all(first)
  await run('bank')

  // 2. 플랫폼을 끈다
  await waitForQuietMinute()
  plan = { before: toBank.people, after: answering.people }
  const second = await executeAll(answering)
  await until('은행이 답하기 직전 20건', () => heldCount('after') === 20)
  second.push(...await executeAll(toBank))
  await until('은행에 닿기 전 20건', () => heldCount('before') === 20)
  unlock = await lockWallets(inBank.people)
  second.push(...await executeAll(inBank))
  await until('은행이 처리하는 중 20건', bankIsBusyWith(inBank.people))
  await kill('be', 'SIGKILL')
  step(`${name}   결제 60건을 처리하는 도중에 플랫폼을 강제로 끔`)
  await unlock()
  await Promise.all(second)
  plan = { before: [], after: [] }
  await run('be')

  // 3. 5분이 지난 것으로 바꾸고, 1분마다 도는 복구 작업을 기다린다.
  // 은행에 묻는 것도 초당 10건 제한에 걸려 한 번에 끝나지 않는다. 다 끝나거나, 복구 작업이 한 번 더 돌아도 줄지 않으면 멈춘다.
  await sql("update be.transaction set updated_at = updated_at - interval 6 minute where status in ('PROCESSING', 'UNKNOWN')")
  const countOpen = async () => Number((await sql("select count(*) n from be.transaction where status in ('PROCESSING', 'UNKNOWN')"))[0].n)
  let open = await countOpen()
  step(`${name}   두 서버를 다시 켜고 복구를 기다림. 결과를 모르는 결제 ${open}건`)
  for (let unchanged = 0; open && unchanged < 75; unchanged++) {
    await sleep(1_000)
    const now = await countOpen()
    if (now !== open) { open = now; unchanged = 0 }
  }
  step(`${name}   복구가 끝남. 결과를 모르는 결제 ${open}건`)
  const status = Object.fromEntries((await sql('select transaction_uuid, status from be.transaction')).map((r) => [r.transaction_uuid, r.status]))
  const paid = new Set((await sql("select transaction_uuid from bank.wallet_ledger where direction = 'DEBIT' and status = 'SUCCESS'")).map((r) => r.transaction_uuid))
  return {
    wrong: range(1, 100).filter((i) => status[number[i]] !== (paid.has(number[i]) ? 'SUCCESS' : 'FAILED')).length,
    paid: GROUPS.map(({ people }) => `${people.filter((i) => paid.has(number[i])).length}건`),
    status: GROUPS.map(({ people }) => tally(people.map((i) => status[number[i]]))),
  }
}

export default async function () {
  say()
  await new Promise((done) => middle.listen(PORT.proxy, '127.0.0.1', done))
  const before = await measure('before', '고치기 전'), after = await measure('after', '고친 뒤  ')
  middle.close()
  const both = (a, b) => (a === b ? a : `${a}, ${b}`)
  table([
    ['끈 서버와 시점 (20건씩)', '은행 출금', '고치기 전', '고친 뒤'],
    ...GROUPS.map(({ when }, k) => [when, both(before.paid[k], after.paid[k]), before.status[k], after.status[k]]),
  ])
  table([
    ['', '고치기 전', '고친 뒤'],
    ['은행 기록과 다르게 끝난 결제', `${before.wrong}건`, `${after.wrong}건`],
  ])
}
