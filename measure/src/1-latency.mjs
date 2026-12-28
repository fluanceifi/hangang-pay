// 1. 요청 제한으로도 줄지 않던 응답 시간 줄이기
import { execFile } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { say, step, table } from './print.mjs'
import { sleep, start } from './servers.mjs'

const ROUNDS = 2

export const how = [
  '한 가맹점에 초당 70건의 결제를 60초 동안 보냅니다(k6).',
  '은행 처리량은 은행 서버에만 동시에 50건씩 20초 동안 보내 따로 잽니다. 두 번씩 재고, 표에는 평균을 적습니다.',
]

async function k6(script, env, log) {
  await new Promise((done, fail) => execFile('k6', ['run', '-q', '--no-usage-report', `--summary-export=${log}.json`, `--log-output=file=${log}.log`, `src/load/${script}`],
    { env: { ...process.env, ...env }, maxBuffer: 1 << 26 }, (e, _, stderr) => (e ? fail(new Error(`k6 ${script}: ${stderr.slice(-400)}`)) : done())))
  return JSON.parse(readFileSync(`${log}.json`)).metrics
}

// 한 가맹점에 초당 70건을 60초 동안 보낸다. 앞의 15초는 서버를 데우는 구간이라 재지 않는다.
// open-in-view는 정하지 않는다. 고치기 전 코드의 기본값은 켜짐이고, 고친 뒤에는 꺼짐이다.
async function measureLimit(code, log) {
  await start({ code, users: 1_500, merchants: 1, balance: 100_000_000 })
  await k6('limit.js', { USERS: 500, FIRST: 1001, RATE: 30, HOLD: '15s', RUN: 9 }, `${log}-warmup`)
  await sleep(6_000)
  const { passed, refused } = await k6('limit.js', { USERS: 1_000, FIRST: 1, RATE: 70, HOLD: '60s', RUN: 1 }, log)
  return { passed: passed['p(95)'] / 1_000, refused: refused.avg / 1_000 }
}

// 지갑이 800개 있는 은행에 직접, 사용자와 가맹점이 모두 다른 결제를 동시에 50건씩 보낸다
async function measureBank(code, log) {
  await start({ code, users: 400, merchants: 400, balance: 100_000_000, only: 'bank' })
  await k6('bank.js', { HOLD: '8s' }, `${log}-warmup`)
  return (await k6('bank.js', { HOLD: '20s' }, log)).ok.rate
}

const seconds = (v) => `${v.toFixed(v >= 10 ? 1 : v >= 0.1 ? 2 : 3)}초`
const perSecond = (v) => `초당 ${v.toFixed(0)}건`
// 나아진 정도는 버림으로 적는다. 99%를 넘으면 소수 첫째 자리까지 적는다.
const percent = (v) => `${v > 0.99 && v < 1 ? Math.floor(v * 1_000) / 10 : Math.floor(v * 100)}%`

export default async function (logDir) {
  const seen = { before: [], after: [] }
  say()
  for (let round = 1; round <= ROUNDS; round++) {
    for (const [code, name] of [['before', '고치기 전'], ['after', '고친 뒤  ']]) {
      const { passed, refused } = await measureLimit(code, `${logDir}/k6-limit-${code}-${round}`)
      const bank = await measureBank(code, `${logDir}/k6-bank-${code}-${round}`)
      seen[code].push({ passed, refused, bank })
      step(`${round}회 ${name}   성공 p95 ${seconds(passed)}, 거절 평균 ${seconds(refused)}, 은행 ${perSecond(bank)}`)
    }
  }
  const mean = (code, key) => seen[code].reduce((sum, x) => sum + x[key], 0) / ROUNDS
  const row = (what, key, format, gain) => [what, format(mean('before', key)), format(mean('after', key)), gain(mean('before', key), mean('after', key))]
  const shorter = (a, b) => `${percent(1 - b / a)} 단축`, more = (a, b) => `${percent(b / a - 1)} 증가`
  table([
    ['', '고치기 전', '고친 뒤', '개선'],
    row('성공한 결제 p95', 'passed', seconds, shorter),
    row('거절(429) 평균 응답', 'refused', seconds, shorter),
    row('은행 서버 처리량', 'bank', perSecond, more),
  ])
}
