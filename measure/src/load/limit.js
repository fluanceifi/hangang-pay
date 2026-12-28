// 한 가맹점에 초당 RATE건의 결제를 보낸다. 한 사람이 다섯 번 넘게 결제하지 않으므로, 걸리는 제한은 은행으로 나가는 전체 제한이다.
import http from 'k6/http'
import exec from 'k6/execution'
import { Trend } from 'k6/metrics'

const BE = 'http://127.0.0.1:18090/api/v1'
const USERS = Number(__ENV.USERS), FIRST = Number(__ENV.FIRST)
const passed = new Trend('passed', true), refused = new Trend('refused', true)
const json = { 'Content-Type': 'application/json' }

export const options = {
  setupTimeout: '300s',
  scenarios: { pay: { executor: 'constant-arrival-rate', rate: Number(__ENV.RATE), timeUnit: '1s', duration: __ENV.HOLD, preAllocatedVUs: 800, maxVUs: 800, gracefulStop: '90s' } },
}

export function setup() {
  const cookies = []
  for (let first = FIRST; first < FIRST + USERS; first += 40) {
    const logins = []
    for (let i = first; i < Math.min(first + 40, FIRST + USERS); i++) {
      // 쿠키 저장소를 따로 써야 사람마다 다른 세션을 받는다
      logins.push({ method: 'POST', url: `${BE}/auth/users/login`, body: JSON.stringify({ phoneNumber: '010' + String(i).padStart(8, '0'), password: 'password' }), params: { headers: json, jar: new http.CookieJar() } })
    }
    for (const r of http.batch(logins)) {
      if (r.status !== 200) throw new Error(`login ${r.status} ${r.body}`)
      cookies.push(Object.entries(r.cookies).map(([name, value]) => `${name}=${value[0].value}`).join('; '))
    }
  }
  return cookies
}

export default function (cookies) {
  const n = exec.scenario.iterationInTest
  const params = { headers: Object.assign({ Cookie: cookies[n % USERS] }, json) }
  const requestKey = `0000000${__ENV.RUN}-0000-4000-8000-${String(n).padStart(12, '0')}`
  const attempt = http.post(`${BE}/payment/intents`, JSON.stringify({ merchantPartyId: 1, amount: 1 + n, itemName: 'k6', requestKey }), params)
  if (attempt.status >= 300) return console.log('attempt', attempt.status, attempt.body)
  const r = http.post(`${BE}/payment/${attempt.json('result.transactionUuid')}/execute`, JSON.stringify({ paymentPin: '123456' }), params)
  if (r.status === 200) passed.add(r.timings.duration)
  else if (r.status === 429) refused.add(r.timings.duration)
  else console.log('execute', r.status, r.body)
}
