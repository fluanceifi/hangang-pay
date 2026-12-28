// 두 서버(플랫폼, 은행)와 모의 블록체인을 켜고 끈다. 켤 때마다 DB, Redis, RabbitMQ를 비우고 시험용 사용자와 가맹점을 넣는다.
import { spawn } from 'node:child_process'
import { closeSync, existsSync, openSync, readFileSync, statSync } from 'node:fs'
import Redis from 'ioredis'
import mysql from 'mysql2/promise'

export const PORT = { be: 18090, bank: 18091, chain: 18546, proxy: 18093 }
export const pool = mysql.createPool({ host: 'mysql', user: 'root', password: 'root', timezone: 'Z' })
export const redis = new Redis({ host: 'redis' })
export const sleep = (ms) => new Promise((done) => setTimeout(done, ms))
export const range = (from, to) => Array.from({ length: to - from + 1 }, (_, k) => from + k)

export async function sql(query, values) {
  const [rows] = await pool.query(query, values)
  return rows
}

/** 시험용 지갑 주소. 번호만 보고 누구 지갑인지 알 수 있다. */
export const userWallet = (i) => '0x' + (0x10000000 + i).toString(16).padStart(40, '0')
export const merchantWallet = (i) => '0x' + (0x20000000 + i).toString(16).padStart(40, '0')

/** 서버를 새로 켤 때마다 하나씩 는다. DB를 비우면 전에 받은 로그인이 쓸모없어지므로 api.mjs가 이 값으로 구분한다. */
export let startCount = 0

let logDir = '.', settings, processes = {}
export const logTo = (dir) => { logDir = dir }

const datasource = (db) => [
  `--spring.datasource.url=jdbc:mysql://mysql:3306/${db}?allowPublicKeyRetrieval=true&useSSL=false&serverTimezone=Asia/Seoul`,
  '--spring.datasource.username=root', '--spring.datasource.password=root', '--spring.jpa.hibernate.ddl-auto=update',
  '--spring.profiles.active=measure', '--logging.level.root=WARN', '--logging.level.family.fisa=INFO',
]

const commands = {
  chain: () => ['node', ['src/chain.mjs', PORT.chain]],
  bank: ({ code }) => ['java', ['-Xmx700m', '-jar', `${code}/bank.jar`, `--server.port=${PORT.bank}`, ...datasource('bank'), '--spring.rabbitmq.host=rabbitmq']],
  be: ({ code, bankPort, openInView }) => ['java', ['-Xmx1g', '-jar', `${code}/be.jar`, `--server.port=${PORT.be}`, ...datasource('be'),
    '--spring.data.redis.host=redis', `--bank.base-url=http://127.0.0.1:${bankPort}`, '--app.cors.allowed-origins=http://localhost:3000',
    ...(openInView === undefined ? [] : [`--spring.jpa.open-in-view=${openInView}`])]],
}

const gone = (child) => child.exitCode !== null || child.signalCode !== null

export async function run(name) {
  const [command, args] = commands[name](settings)
  const file = `${logDir}/${name}.log`, old = existsSync(file) ? statSync(file).size : 0
  const log = openSync(file, 'a')
  const child = spawn(command, args, { stdio: ['ignore', log, log] })
  closeSync(log)
  child.exited = new Promise((done) => child.once('exit', done))
  processes[name] = child
  if (name === 'chain') return
  // 요청을 받기 시작한 뒤에도 RabbitMQ를 연결하다가 꺼질 수 있다. 다 켜졌다고 적은 기록까지 기다린다.
  for (let k = 0; k < 360 && !gone(child); k++) {
    if (readFileSync(file).subarray(old).includes('Application in ')) return
    await sleep(500)
  }
  throw new Error(`${name} 서버가 켜지지 않았습니다. ${file} 를 보세요.`)
}

/** signal을 SIGKILL로 주면 하던 일을 마치지 못하고 바로 죽는다. */
export async function kill(name, signal = 'SIGTERM') {
  const child = processes[name]
  if (!child) return
  delete processes[name]
  child.kill(signal)
  await child.exited
}

/** 모두 끈다. 끄기 전에 스스로 꺼진 서버가 있었다면 그 시험의 숫자는 믿을 수 없으므로 오류로 알린다. */
export async function stop() {
  const dead = Object.keys(processes).filter((name) => gone(processes[name]))
  for (const name of ['be', 'bank', 'chain']) await kill(name)
  if (dead.length) throw new Error(`시험 도중에 서버가 꺼졌습니다: ${dead.join(', ')}. ${logDir} 의 기록을 보세요.`)
}

/**
 * code: before(고치기 전) 또는 after(고친 뒤). openInView를 주지 않으면 그 코드의 설정을 그대로 쓴다.
 * bankPort: 플랫폼이 은행이라고 믿는 포트. 중간에 끼어드는 서버를 둘 때 바꾼다.
 */
export async function start({ code, users, merchants, balance = 1_000_000, bankPort = PORT.bank, openInView, only }) {
  await stop()
  startCount++
  settings = { code, bankPort, openInView }
  await Promise.all([emptyRabbit(), redis.flushall()])
  await sql('drop database if exists be'); await sql('drop database if exists bank')
  await sql('create database be'); await sql('create database bank')
  await Promise.all(['chain', 'bank', 'be'].filter((name) => name !== 'be' || only !== 'bank').map(run))
  await seedBank(users, merchants, balance)
  if (only !== 'bank') await seedPlatform(users, merchants)
}

async function emptyRabbit() {
  const api = (method, path, body) => fetch(`http://rabbitmq:15672/api/${path}`, {
    method, body: body && JSON.stringify(body),
    headers: { Authorization: 'Basic ' + Buffer.from('guest:guest').toString('base64'), 'Content-Type': 'application/json' },
  }).then((r) => { if (!r.ok && r.status !== 404) throw new Error(`RabbitMQ ${method} ${path}: ${r.status}`) })
  await api('DELETE', 'vhosts/%2F')
  await api('PUT', 'vhosts/%2F')
  await api('PUT', 'permissions/%2F/guest', { configure: '.*', write: '.*', read: '.*' })
}

// 누구나 아는 시험용 개인키(1)다. 모의 블록체인에서만 쓴다.
const KEY = '1'.padStart(64, '0')
const PASSWORD = '$2a$04$jzbnoJJyAX7z2zqWim11h.c4Uu0s00F675cwKrASgFoh4vnxk7KGW' // password
const PIN = '$2a$10$T6uDRHs4W9SUHS/RhF2U/e2KGbqmGCDzSc5bd8JSrz/dHc05O3Pe.' // 123456, 앱과 같은 세기(BCrypt 10)

const insert = (table, columns, rows) => sql(
  `insert into ${table} (${columns}, created_at, updated_at) values ${rows.map((r) => `(${r.map(() => '?')}, now(), now())`)}`, rows.flat())

async function seedBank(users, merchants, balance) {
  await insert('bank.institution', 'id, institution_code, institution_name, rpc_endpoint, encrypted_private_key, wallet_address',
    [[1, 'BOK', 'bok', `http://127.0.0.1:${PORT.chain}`, KEY, '0x7e5f4552091a69125d5dfcb7b8c2659029395bdf']])
  await insert('bank.contract', 'institution_id, name, address', [[1, 'LOCAL_CURRENCY', '0x' + 'def'.padStart(40, '0')]])
  await insert('bank.bank_wallet', 'institution_id, wallet_address, encrypted_private_key, balance', [
    ...range(1, merchants).map((i) => [1, merchantWallet(i), KEY, 0]), ...range(1, users).map((i) => [1, userWallet(i), KEY, balance])])
}

/** 가맹점 i의 party_id는 i, 사용자 i의 party_id는 가맹점 수 + i다. */
async function seedPlatform(users, merchants) {
  const M = range(1, merchants), U = range(1, users), no = (i) => String(i).padStart(8, '0')
  await insert('be.institution', 'id, institution_code, institution_name', [[1, 'BOK', 'bok']])
  await insert('be.party', 'id, party_type', [...M.map((i) => [i, 'MERCHANT']), ...U.map((i) => [merchants + i, 'USER'])])
  await insert('be.merchant', 'party_id, username, password_hash, payment_pin_hash, business_number, merchant_name, owner_name',
    M.map((i) => [i, `m${i}`, PASSWORD, PIN, `88${no(i)}`, `shop${i}`, 'o']))
  await insert('be.users', 'party_id, username, password_hash, payment_pin_hash, phone_number', U.map((i) => [merchants + i, `u${i}`, PASSWORD, PIN, `010${no(i)}`]))
  await insert('be.wallet', 'party_id, institution_id, address', [...M.map((i) => [i, 1, merchantWallet(i)]), ...U.map((i) => [merchants + i, 1, userWallet(i)])])
}
