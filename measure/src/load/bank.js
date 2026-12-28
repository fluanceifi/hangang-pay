// 은행만 직접 부른다. 동시에 50건씩, 저마다 다른 사용자가 다른 가맹점에 낸다.
import http from 'k6/http'
import { Counter } from 'k6/metrics'

const ok = new Counter('ok')
export const options = { scenarios: { pay: { executor: 'constant-vus', vus: 50, duration: __ENV.HOLD } } }

const wallet = (n) => '0x' + n.toString(16).padStart(40, '0')
const uuid = () => 'xxxxxxxx-xxxx-4xxx-8xxx-xxxxxxxxxxxx'.replace(/x/g, () => Math.floor(Math.random() * 16).toString(16))

export default function () {
  const r = http.post('http://127.0.0.1:18091/api/v1/transactions/payment', JSON.stringify({
    transactionUuid: uuid(), fromWalletAddress: wallet(0x10000000 + __VU), toWalletAddress: wallet(0x20000000 + __VU), amount: 1,
  }), { headers: { 'Content-Type': 'application/json' } })
  if (r.status < 300) ok.add(1)
  else console.log(r.status, r.body)
}
