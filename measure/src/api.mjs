// 플랫폼 서버에 보내는 요청: 로그인, 결제 시도와 실행, 취소
import { randomUUID } from 'node:crypto'
import { PORT, redis, sleep, sql, startCount } from './servers.mjs'

export const BE = `http://127.0.0.1:${PORT.be}/api/v1`, BANK = `http://127.0.0.1:${PORT.bank}/api/v1`
const PIN = '123456'

export async function call(method, url, body, cookie) {
  const r = await fetch(url, {
    method, body: body && JSON.stringify(body), headers: { 'Content-Type': 'application/json', ...(cookie && { Cookie: cookie }) },
  })
  const json = await r.json().catch(() => null)
  return { status: r.status, code: json?.code, result: json?.result, cookie: r.headers.getSetCookie().map((c) => c.split(';')[0]).join('; ') }
}

const cookies = {}
async function login(role, i) {
  const no = String(i).padStart(8, '0'), key = `${startCount} ${role} ${i}`
  cookies[key] ??= call('POST', `${BE}/auth/${role}/login`, { password: 'password', ...(role === 'users' ? { phoneNumber: `010${no}` } : { businessNumber: `88${no}` }) })
    .then((r) => { if (r.status !== 200) throw new Error(`로그인 ${role} ${i}: ${r.status} ${r.code}`); return r.cookie })
  return cookies[key]
}
export const user = (i) => login('users', i), merchant = (i) => login('merchants', i)

/** 결제 시도. 서버가 결제 번호를 만들어 돌려준다. */
export const attempt = async (i, merchantPartyId, amount, requestKey = randomUUID()) =>
  call('POST', `${BE}/payment/intents`, { merchantPartyId, amount, itemName: 'measure', requestKey }, await user(i))

/** 결제 실행. PIN을 넣으면 은행이 출금한다. */
export const execute = async (i, number) => call('POST', `${BE}/payment/${number}/execute`, { paymentPin: PIN }, await user(i))

/** 사용자 i가 가맹점 i에게 결제한다. 은행으로 나가는 제한(초당 10건)에 걸리면 1초 뒤 같은 번호로 다시 실행한다. */
export async function pay(i, amount) {
  const number = (await attempt(i, i, amount)).result.transactionUuid
  for (let n = 0; n < 5; n++) {
    const done = await execute(i, number)
    if (done.status === 200) return { i, number, id: (await sql('select id from be.transaction where transaction_uuid = ?', [number]))[0].id }
    if (done.status !== 429) throw new Error(`결제 ${i}: ${done.status} ${done.code}`)
    await sleep(1100)
  }
  throw new Error(`결제 ${i}: 요청 제한이 풀리지 않음`)
}

export const cancel = async (payment, amount, requestKey) =>
  call('POST', `${BE}/merchant/payments/${payment.id}/cancel`, { paymentPin: PIN, amount, requestKey }, await merchant(payment.i))

/** 시험이 요청 제한에 걸리지 않게, 이미 쓴 횟수를 지운다. */
export async function clearLimits(pattern) {
  const keys = await redis.keys(pattern)
  if (keys.length) await redis.del(keys)
}

export async function inGroups(list, size, work) {
  const out = []
  for (let k = 0; k < list.length; k += size) out.push(...await Promise.all(list.slice(k, k + size).map(work)))
  return out
}

export const tally = (list) => Object.entries(Object.groupBy(list, (x) => x)).map(([k, v]) => `${k} ${v.length}건`).join(', ')
