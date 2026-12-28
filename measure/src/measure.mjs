// 시험을 돌려 결과를 터미널에 적는다. usage: measure [시험 번호 ...]  번호가 없으면 모두 돌린다.
import { mkdirSync } from 'node:fs'
import { cpus, totalmem } from 'node:os'
import { now, say, saveTo } from './print.mjs'
import { logTo, stop } from './servers.mjs'

const TESTS = {
  1: ['latency', '요청 제한으로도 줄지 않던 응답 시간 줄이기'],
  2: ['duplicate', '같은 결제가 두 번 실행되지 않게 하기'],
  3: ['expiry', '버려진 결제를 안전하게 만료시키기'],
  4: ['recovery', '답을 받지 못한 결제를 끝까지 확정하기'],
  5: ['partial-cancel', '나눠서 취소해도 남은 금액을 지키기'],
  6: ['chain', '블록체인 반영을 분리하고 순서 지키기'],
}

const asked = process.argv.slice(2), wrong = asked.filter((x) => !TESTS[x])
if (wrong.length) {
  console.error(`시험 번호는 1부터 6까지입니다: ${wrong.join(', ')}`)
  process.exit(1)
}

const startedAt = now(), dir = `results/${startedAt.replace(/[-:]/g, '').replace(' ', '-')}`
mkdirSync(dir, { recursive: true })
saveTo(`${dir}/result.txt`)
say()
say(`${startedAt}, CPU ${cpus().length}코어, 메모리 ${Math.round(totalmem() / 2 ** 30)}GB`)

for (const number of asked.length ? asked : Object.keys(TESTS)) {
  const [name, title] = TESTS[number], logDir = `${dir}/${number}-${name}`, from = Date.now()
  mkdirSync(logDir)
  logTo(logDir)
  const { how, default: measure } = await import(`./${number}-${name}.mjs`)
  say()
  say(`${number}. ${title}`, { bold: true })
  how.forEach((line) => say(`  ${line}`))
  try {
    await measure(logDir)
    await stop()
  } catch (e) {
    process.exitCode = 1
    say(`  시험하지 못했습니다: ${e.message}`)
    await stop().catch(() => {})
  }
  say()
  say(`  ${Math.round((Date.now() - from) / 1000)}초 걸림`)
}
process.exit()
