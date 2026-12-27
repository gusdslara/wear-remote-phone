import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { connect, type AddressInfo, type Socket } from 'node:net'
import { after, test } from 'node:test'
import { setTimeout as wait } from 'node:timers/promises'
import { createWearPhoneServer, type WearPhoneRelayOptions } from './server.ts'

const TOKEN = randomBytes(24).toString('base64url')
const tokenHash = createHash('sha256').update(TOKEN).digest('hex')
const servers: ReturnType<typeof createWearPhoneServer>[] = []
const sockets: Socket[] = []
after(() => { sockets.forEach(s => s.destroy()); servers.forEach(s => s.close()) })

async function start(options: WearPhoneRelayOptions = {}) {
  const server = createWearPhoneServer({ tokenHash, ...options })
  servers.push(server)
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  return (server.address() as AddressInfo).port
}
const room = () => randomBytes(32).toString('hex')

class Ws {
  status = 0
  head = ''
  data = Buffer.alloc(0)
  closed = false
  autoPong = true
  socket: Socket
  private raw = Buffer.alloc(0)
  constructor(socket: Socket) {
    this.socket = socket
    socket.on('data', c => { this.raw = Buffer.concat([this.raw, c as Buffer]); this.parse() })
    socket.on('close', () => { this.closed = true })
    socket.on('error', () => {})
  }
  private parse() {
    if (!this.status) {
      const end = this.raw.indexOf('\r\n\r\n')
      if (end < 0) return
      this.head = this.raw.subarray(0, end).toString()
      this.status = Number(this.head.split(' ')[1])
      this.raw = this.raw.subarray(end + 4)
    }
    if (this.status !== 101) return
    while (this.raw.length >= 2) {
      let len = this.raw[1] & 0x7f, at = 2
      if (len === 126) { if (this.raw.length < 4) return; len = this.raw.readUInt16BE(2); at = 4 }
      else if (len === 127) { if (this.raw.length < 10) return; len = Number(this.raw.readBigUInt64BE(2)); at = 10 }
      if (this.raw.length < at + len) return
      const op = this.raw[0] & 15, body = this.raw.subarray(at, at + len)
      this.raw = this.raw.subarray(at + len)
      if (op === 2) this.data = Buffer.concat([this.data, body])
      if (op === 8) { this.closed = true; this.socket.end() }
      if (op === 9 && this.autoPong) this.frame(10, body)
    }
  }
  frame(op: number, body: Buffer) {
    const ext = body.length < 126 ? 0 : body.length < 65536 ? 2 : 8
    const h = Buffer.alloc(2 + ext + 4)
    h[0] = 0x80 | op
    h[1] = 0x80 | (ext === 0 ? body.length : ext === 2 ? 126 : 127)
    if (ext === 2) h.writeUInt16BE(body.length, 2)
    if (ext === 8) h.writeBigUInt64BE(BigInt(body.length), 2)
    this.socket.write(Buffer.concat([h, body])) // máscara zero
  }
  send(body: Buffer | string) { this.frame(2, Buffer.from(body)) }
}

async function until(what: () => boolean, ms = 3000) {
  const end = Date.now() + ms
  while (!what()) { assert.ok(Date.now() < end, 'tempo esgotado: ' + what); await wait(5) }
}

async function open(port: number, query: string, { token = TOKEN as string | null, headers = '' } = {}) {
  const socket = connect(port, '127.0.0.1')
  const ws = new Ws(socket)
  sockets.push(socket)
  await once(socket, 'connect')
  socket.write('GET /wearphone/ws?' + query + ' HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
    'Sec-WebSocket-Key: ' + randomBytes(16).toString('base64') + '\r\n' +
    (token ? 'Authorization: Bearer ' + token + '\r\n' : '') + headers + '\r\n')
  await until(() => ws.status !== 0)
  return ws
}

test('não inicia sem senha, a não ser em desenvolvimento', () => {
  assert.throws(() => createWearPhoneServer({}), /WEARPHONE_TOKEN_HASH/)
  createWearPhoneServer({ allowNoToken: true }).close()
  const env = { ...process.env, WEARPHONE_TOKEN_HASH: '', PORT: '1' }
  const run = spawnSync(process.execPath, [new URL('./server.ts', import.meta.url).pathname], { env, timeout: 10_000 })
  assert.equal(run.status, 1)
  assert.match(run.stderr.toString(), /WEARPHONE_TOKEN_HASH/)
})

test('senha só pelo cabeçalho; na URL não vale', async () => {
  const port = await start(), r = room()
  assert.equal((await open(port, `role=phone&room=${r}`)).status, 101)
  assert.equal((await open(port, `role=phone&room=${r}&token=${TOKEN}`, { token: null })).status, 401)
  assert.equal((await open(port, `role=phone&room=${r}`, { token: 'errada' })).status, 401)
})

test('senhas erradas bloqueiam o IP por um tempo, sem afetar os outros', async () => {
  const port = await start({ maxFailures: 3, blockMs: 300, trustedProxies: ['127.0.0.1'] }), q = `role=phone&room=${room()}`
  const a = { headers: 'X-Forwarded-For: 203.0.113.7\r\n' }, b = { headers: 'X-Forwarded-For: 203.0.113.8\r\n' }
  for (let i = 0; i < 3; i++) assert.equal((await open(port, q, { ...a, token: 'x' + i })).status, 401)
  const blocked = await open(port, q, a)
  assert.equal(blocked.status, 429)
  assert.match(blocked.head, /Retry-After: \d+/)
  assert.equal((await open(port, q, b)).status, 101)
  await wait(350)
  assert.equal((await open(port, q, a)).status, 101)
})

test('X-Forwarded-For de quem não é o proxy é ignorado, e só o último item conta', async () => {
  const q = `role=phone&room=${room()}`
  const direct = await start({ maxFailures: 2 })
  for (let i = 0; i < 2; i++) await open(direct, q, { token: 'x', headers: `X-Forwarded-For: 198.51.100.${i}\r\n` })
  assert.equal((await open(direct, q, { headers: 'X-Forwarded-For: 198.51.100.9\r\n' })).status, 429)
  const proxied = await start({ maxFailures: 2, trustedProxies: ['127.0.0.0/8'] })
  for (let i = 0; i < 2; i++) await open(proxied, q, { token: 'x', headers: `X-Forwarded-For: 198.51.100.${i}, 203.0.113.1\r\n` })
  assert.equal((await open(proxied, q, { headers: 'X-Forwarded-For: 203.0.113.1\r\n' })).status, 429)
})

test('limita conexões abertas por IP e devolve a vaga ao fechar', async () => {
  const port = await start({ maxPerIp: 2 })
  const a = await open(port, `role=phone&room=${room()}`)
  await open(port, `role=phone&room=${room()}`)
  assert.equal((await open(port, `role=phone&room=${room()}`)).status, 429)
  a.socket.destroy()
  await wait(50)
  assert.equal((await open(port, `role=phone&room=${room()}`)).status, 101)
})

test('limita pedidos por minuto e salas', async () => {
  const port = await start({ maxPerMinute: 3 })
  for (let i = 0; i < 3; i++) assert.equal((await open(port, `role=phone&room=${room()}`)).status, 101)
  assert.equal((await open(port, `role=phone&room=${room()}`)).status, 429)
  const small = await start({ maxRooms: 1 })
  assert.equal((await open(small, `role=phone&room=${room()}`)).status, 101)
  assert.equal((await open(small, `role=phone&room=${room()}`)).status, 503)
})

test('relógio que chega antes do celular não perde o primeiro byte', async () => {
  const port = await start(), r = room()
  const watch = await open(port, `role=watch&room=${r}`)
  watch.send('oi')
  await wait(50)
  const phone = await open(port, `role=phone&room=${r}`)
  await until(() => phone.data.toString() === 'oi')
  phone.send('ola')
  await until(() => watch.data.toString() === 'ola')
})

test('outro relógio não derruba quem está em uso', async () => {
  const port = await start({ busyMs: 300 }), r = room()
  const phone = await open(port, `role=phone&room=${r}`)
  const first = await open(port, `role=watch&room=${r}&id=relogio-um`)
  first.send('1')
  await until(() => phone.data.length === 1)
  for (let i = 0; i < 5; i++) {
    assert.equal((await open(port, `role=watch&room=${r}&id=relogio-dois`)).status, 409)
    assert.equal((await open(port, `role=watch&room=${r}`)).status, 409)
    first.send('1')
  }
  await until(() => phone.data.length === 6)
  assert.equal(first.closed, false)
  assert.equal(phone.closed, false)
  // Parou de falar: o lugar fica livre.
  await wait(350)
  assert.equal((await open(port, `role=watch&room=${r}&id=relogio-dois`)).status, 101)
})

test('o mesmo relógio, em outra rede, volta na hora e o celular recomeça', async () => {
  const port = await start(), r = room()
  let phone = await open(port, `role=phone&room=${r}`)
  const old = await open(port, `role=watch&room=${r}&id=relogio-um`)
  old.send('velho')
  await until(() => phone.data.length === 5)
  const again = await open(port, `role=watch&room=${r}&id=relogio-um`)
  assert.equal(again.status, 101)
  again.send('novo')
  // O celular tinha a cifra da conexão velha: precisa cair, e não receber bytes da nova no meio.
  await until(() => phone.closed && old.closed)
  assert.equal(phone.data.toString(), 'velho')
  phone = await open(port, `role=phone&room=${r}`)
  await until(() => phone.data.toString() === 'novo')
  assert.equal(again.closed, false)
})

test('celular que reconecta derruba só a sessão que já estava ligada', async () => {
  const port = await start(), r = room()
  await open(port, `role=phone&room=${r}`)
  const watch = await open(port, `role=watch&room=${r}&id=relogio-um`)
  const phone = await open(port, `role=phone&room=${r}`)
  await wait(50)
  assert.equal(watch.closed, false) // ainda não tinha falado
  watch.send('a')
  await until(() => phone.data.length === 1)
  await open(port, `role=phone&room=${r}`)
  await until(() => watch.closed)
})

test('par que some sem avisar é percebido pelo ping', async () => {
  const port = await start({ pingIntervalMs: 100 }), r = room()
  const phone = await open(port, `role=phone&room=${r}`)
  const watch = await open(port, `role=watch&room=${r}`)
  watch.send('a')
  await until(() => phone.data.length === 1)
  watch.autoPong = false
  await until(() => phone.closed, 1000)
})

test('destino lento segura a origem em vez de perder dados', async () => {
  const port = await start({ pingIntervalMs: 1000 }), r = room()
  const watch = await open(port, `role=watch&room=${r}`)
  const phone = await open(port, `role=phone&room=${r}`)
  const block = Buffer.alloc(400 * 1024)
  for (let i = 0; i < block.length; i++) block[i] = i % 251
  watch.socket.pause()
  for (let i = 0; i < 60; i++) phone.send(block)
  await wait(700)
  watch.socket.resume()
  await until(() => watch.data.length === 60 * block.length, 10_000)
  for (let i = 0; i < 60; i++) assert.ok(watch.data.subarray(i * block.length, (i + 1) * block.length).equals(block))
})

test('caminho ou sala inválidos', async () => {
  const port = await start()
  assert.equal((await open(port, 'role=phone&room=abc')).status, 400)
  assert.equal((await open(port, `role=outro&room=${room()}`)).status, 400)
  const res = await fetch(`http://127.0.0.1:${port}/health`)
  assert.equal(res.status, 200)
})
