// 모의 블록체인. 실제 Besu 대신 이더리움의 거래 번호(nonce) 규칙만 흉내 낸다.
// 다음 번호보다 작거나 이미 쓰인 번호는 거절하고, 2초마다 번호 순서대로 확정한다. 받은 거래 수는 /stat 에서 본다.
import http from 'node:http'
import sha3 from 'js-sha3'

const waiting = new Map(), receipts = new Map()
let next = 0, block = 100, accepted = 0, refused = 0

// 서명한 거래(RLP)의 첫 칸이 번호다
function nonceOf(raw) {
  const at = raw[0] >= 0xf8 ? raw[0] - 0xf6 : 1
  if (raw[at] < 0x80) return raw[at]
  const size = raw[at] - 0x80
  return size ? raw.readUIntBE(at + 1, size) : 0
}

function pendingNonce() {
  let n = next
  while (waiting.has(n)) n++
  return n
}

setInterval(() => {
  block++
  for (; waiting.has(next); next++) {
    receipts.set(waiting.get(next), block)
    waiting.delete(next)
  }
}, 2000)

const hex = (n) => '0x' + n.toString(16)
const word = (n) => '0x' + n.toString(16).padStart(64, '0')
const methods = {
  eth_getTransactionCount: () => hex(pendingNonce()),
  eth_sendRawTransaction([data]) {
    const raw = Buffer.from(data.slice(2), 'hex'), nonce = nonceOf(raw)
    if (nonce < next || waiting.has(nonce)) {
      refused++
      throw new Error(nonce < next ? 'Nonce too low' : 'Replacement transaction underpriced')
    }
    const hash = '0x' + sha3.keccak256(raw)
    waiting.set(nonce, hash)
    accepted++
    return hash
  },
  eth_getTransactionReceipt([hash]) {
    const mined = receipts.get(hash)
    return mined === undefined ? null : {
      transactionHash: hash, transactionIndex: '0x0', blockHash: word(mined), blockNumber: hex(mined),
      cumulativeGasUsed: '0x5208', gasUsed: '0x5208', contractAddress: null, status: '0x1',
      from: '0x' + '1'.padStart(40, '0'), to: '0x' + 'def'.padStart(40, '0'), logs: [], logsBloom: '0x0',
    }
  },
  eth_call: () => word(1),
}

http.createServer((req, res) => {
  if (req.url === '/stat') return res.end(JSON.stringify({ accepted, refused }))
  const chunks = []
  req.on('data', (c) => chunks.push(c)).on('end', () => {
    const { id, method, params } = JSON.parse(Buffer.concat(chunks))
    const answer = { jsonrpc: '2.0', id }
    try {
      answer.result = methods[method] ? methods[method](params) : '0x1'
    } catch (e) {
      answer.error = { code: -32000, message: e.message }
    }
    res.setHeader('Content-Type', 'application/json').end(JSON.stringify(answer))
  })
}).listen(Number(process.argv[2]), '127.0.0.1')
