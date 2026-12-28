// 실제 MySQL에서 도는 JUnit 시험을 돌리고, 시험이 남긴 기록에서 숫자를 꺼낸다. 컴파일은 image/tests.sh가 해 두었다.
import { execFile } from 'node:child_process'
import { existsSync, readdirSync, writeFileSync } from 'node:fs'
import { sql, stop } from './servers.mjs'

const PACKAGE = 'family.fisa.hangangpay.domain.transaction.'
const LIB = 'after/test/lib'

/**
 * variant: fixed(지금 코드 그대로) 또는 image/variants의 파일 이름. show: 센 숫자를 표에 적는 방법.
 * 코드가 달라져 만들지 못한 비교는 '비교 없음'이 된다.
 */
export async function junit({ variant, test, pattern, show, logDir }) {
  const dir = `after/test/${variant}`
  if (!existsSync(dir)) return '비교 없음'
  await stop()
  await sql('drop database if exists test')
  await sql('create database test')
  const classpath = [...['main', 'test', 'resources/main', 'resources/test'].map((x) => `${dir}/${x}`), `${LIB}/*`].join(':')
  const mockito = `${LIB}/${readdirSync(LIB).find((x) => x.startsWith('mockito-core-'))}` // JDK가 아닌 JRE에서는 직접 붙여 줘야 한다
  const log = await new Promise((done) => execFile('java',
    [`-javaagent:${mockito}`, '-cp', classpath, 'org.junit.platform.console.ConsoleLauncher', 'execute', `--select-method=${PACKAGE}${test}`, '--disable-banner'],
    { maxBuffer: 1 << 28, env: { ...process.env, MYSQL_TEST_URL: 'jdbc:mysql://mysql:3306/test?allowPublicKeyRetrieval=true&useSSL=false', MYSQL_TEST_PASSWORD: 'root' } },
    // 조건을 뺀 코드에서는 시험이 실패하는 것이 맞다. 그래서 성공 여부가 아니라 센 숫자를 본다.
    (_, stdout, stderr) => done(stdout + stderr)))
  writeFileSync(`${logDir}/junit-${variant}-${test.split('#')[1]}.log`, log)
  const found = log.match(pattern)
  if (!found) throw new Error(`시험 결과를 찾지 못했습니다. ${logDir} 의 junit 기록을 보세요.`)
  return show(found[1])
}
