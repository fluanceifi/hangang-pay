// 6. 블록체인 반영을 분리하고 순서 지키기
import { BANK, call } from './api.mjs'
import { table } from './print.mjs'
import { PORT, range, start } from './servers.mjs'

export const how = ['은행에 가맹점 30곳을 10곳씩 동시에 등록합니다. 등록할 때마다 블록체인에 서명한 거래를 보냅니다.']

// 블록체인이 받아 주지 않은 거래를 센다
async function measure(code) {
  await start({ code, users: 1, merchants: 1, only: 'bank' })
  for (let round = 0; round < 3; round++) {
    await Promise.all(range(1, 10).map(() => call('POST', `${BANK}/bank-wallets`, { institutionId: 1, merchant: true })))
  }
  const { accepted } = await (await fetch(`http://127.0.0.1:${PORT.chain}/stat`)).json()
  return `${30 - accepted}곳`
}

export default async function () {
  table([
    ['', '고치기 전', '고친 뒤'],
    ['블록체인 등록에 실패한 가맹점', await measure('before'), await measure('after')],
  ])
}
