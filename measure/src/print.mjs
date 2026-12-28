// 결과를 터미널에 맞춰 적고, 같은 글을 results 폴더에도 남긴다.
import { appendFileSync } from 'node:fs'

let file
export const saveTo = (path) => { file = path }

export function say(text = '', { bold } = {}) {
  console.log(bold && process.stdout.isTTY ? `\x1b[1m${text}\x1b[0m` : text)
  if (file) appendFileSync(file, `${text}\n`)
}

export const now = () => new Date().toLocaleString('sv-SE', { timeZone: 'Asia/Seoul' })

/** 시험이 어디까지 왔는지 시각과 함께 적는다. */
export const step = (text) => say(`  ${now().slice(11)}  ${text}`)

// 한글은 터미널에서 두 칸을 차지한다
const width = (text) => [...text].reduce((sum, c) => sum + (/[\u1100-\u115f\u2e80-\u9fff\uac00-\ud7a3\uff00-\uff60]/.test(c) ? 2 : 1), 0)

/** 첫 줄이 제목인 표. */
export function table([head, ...rows]) {
  const sizes = head.map((_, k) => Math.max(...[head, ...rows].map((row) => width(row[k]))))
  const line = (row) => `  ${row.map((cell, k) => cell + ' '.repeat(sizes[k] - width(cell))).join('   ')}`.trimEnd()
  say()
  say(line(head), { bold: true })
  say(`  ${'-'.repeat(sizes.reduce((a, b) => a + b + 3))}`)
  rows.forEach((row) => say(line(row)))
}
