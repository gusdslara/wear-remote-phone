import { createHash, timingSafeEqual } from 'node:crypto'
import { createServer, type IncomingMessage, type Server as HttpServer } from 'node:http'
import { BlockList, isIP, Socket } from 'node:net'
import type { Duplex } from 'node:stream'

export type WearPhoneRole = 'phone' | 'watch'

export type WearPhoneRelayOptions = {
  enabled?: boolean
  /** SHA-256 hex da senha. Obrigatório, a não ser com [allowNoToken] (só desenvolvimento). */
  tokenHash?: string
  allowNoToken?: boolean
  /** IPs ou CIDRs do proxy. Só deles o X-Forwarded-For é aceito. */
  trustedProxies?: string[]
  /** Senhas erradas por IP antes do bloqueio, e a duração dele. */
  maxFailures?: number
  blockMs?: number
  /** Pedidos de conexão por IP a cada minuto e conexões abertas ao mesmo tempo. */
  maxPerMinute?: number
  maxPerIp?: number
  /** Um relógio que mandou dados há menos que isso está em uso: outro não toma o lugar dele. */
  busyMs?: number
  maxRooms?: number
  maxPayloadBytes?: number
  pingIntervalMs?: number
}

type Peer = {
  role: WearPhoneRole
  room: string
  socket: Duplex
  closed: boolean
  awaitingPong: boolean
  /** Identifica o aparelho entre conexões: o mesmo aparelho pode tomar o próprio lugar na hora. */
  id: string
  lastData: number
  /** Já trocou dados com o par atual: se um dos dois sai, a sessão do outro não serve mais. */
  linked: boolean
  /** Dados recebidos antes de o par chegar (o "toque de campainha" do relógio). */
  early: Buffer[]
  earlyBytes: number
  chunks: Buffer[]
  buffered: number
  offset: number
  fragments: Buffer[] | null
  fragmentBytes: number
}

type Room = {
  phone?: Peer
  watch?: Peer
}

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'
const WEARPHONE_PATH = '/wearphone/ws'
const DEFAULT_MAX_ROOMS = 64
const DEFAULT_MAX_PAYLOAD = 4 * 1024 * 1024 + 1024
// Cada ping acorda o celular parado: raro o bastante para a bateria, frequente o bastante para o NAT.
const DEFAULT_PING_INTERVAL_MS = 50_000
const DEFAULT_MAX_FAILURES = 10
const DEFAULT_BLOCK_MS = 60_000
const DEFAULT_MAX_PER_MINUTE = 120
const DEFAULT_MAX_PER_IP = 32
const DEFAULT_BUSY_MS = 12_000
const MAX_EARLY = 4096
const MAX_TRACKED_IPS = 20_000
const BACKPRESSURE = 1024 * 1024
const ID_RE = /^[A-Za-z0-9_-]{8,64}$/
const ROOM_RE = /^[a-f0-9]{64}$/i
const TOKEN_HASH_RE = /^[a-f0-9]{64}$/i

function rejectHttp(socket: Duplex, status: number, message: string, extra = '') {
  if (socket.writable && !socket.destroyed) {
    socket.end(
      `HTTP/1.1 ${status} ${message}\r\n` +
      'Connection: close\r\n' +
      extra +
      'Content-Type: text/plain; charset=utf-8\r\n' +
      `Content-Length: ${Buffer.byteLength(message)}\r\n` +
      '\r\n' +
      message,
    )
    return
  }
  socket.destroy()
}

function writeFrame(socket: Duplex, opcode: number, payload: Buffer) {
  if (!socket.writable || socket.destroyed) return
  const len = payload.length
  let header: Buffer
  if (len < 126) {
    header = Buffer.allocUnsafe(2)
    header[0] = 0x80 | (opcode & 0x0f)
    header[1] = len
  } else if (len <= 0xffff) {
    header = Buffer.allocUnsafe(4)
    header[0] = 0x80 | (opcode & 0x0f)
    header[1] = 126
    header.writeUInt16BE(len, 2)
  } else {
    header = Buffer.allocUnsafe(10)
    header[0] = 0x80 | (opcode & 0x0f)
    header[1] = 127
    header.writeBigUInt64BE(BigInt(len), 2)
  }
  socket.cork()
  socket.write(header)
  if (len > 0) socket.write(payload)
  socket.uncork()
}

function closePayload(code: number, reason?: string): Buffer {
  const reasonBytes = reason ? Buffer.from(reason, 'utf8').subarray(0, 123) : Buffer.alloc(0)
  const payload = Buffer.allocUnsafe(2 + reasonBytes.length)
  payload.writeUInt16BE(code, 0)
  if (reasonBytes.length > 0) reasonBytes.copy(payload, 2)
  return payload
}

function closePeer(peer: Peer, code = 1000, reason?: string) {
  if (peer.closed) return
  peer.closed = true
  peer.chunks.length = 0
  peer.buffered = 0
  peer.offset = 0
  peer.fragments = null
  peer.fragmentBytes = 0
  try {
    if (peer.socket.writable && !peer.socket.destroyed) {
      writeFrame(peer.socket, 0x8, closePayload(code, reason))
      peer.socket.end()
    }
  } catch {
    peer.socket.destroy()
  }
  setTimeout(() => {
    if (!peer.socket.destroyed) peer.socket.destroy()
  }, 200).unref()
}

function peekByte(peer: Peer, index: number): number {
  let remaining = index + peer.offset
  for (const chunk of peer.chunks) {
    if (remaining < chunk.length) return chunk[remaining]
    remaining -= chunk.length
  }
  throw new RangeError('Out of bounds peek')
}

function consumeBytes(peer: Peer, length: number): Buffer {
  if (length === 0) return Buffer.alloc(0)
  peer.buffered -= length
  const first = peer.chunks[0]
  if (peer.offset + length <= first.length) {
    const slice = first.subarray(peer.offset, peer.offset + length)
    peer.offset += length
    if (peer.offset === first.length) {
      peer.chunks.shift()
      peer.offset = 0
    }
    return slice
  }
  const out = Buffer.allocUnsafe(length)
  let written = 0
  while (written < length) {
    const head = peer.chunks[0]
    const avail = head.length - peer.offset
    const take = Math.min(avail, length - written)
    head.copy(out, written, peer.offset, peer.offset + take)
    written += take
    peer.offset += take
    if (peer.offset === head.length) {
      peer.chunks.shift()
      peer.offset = 0
    }
  }
  return out
}

function readUInt16(peer: Peer, index: number): number {
  return (peekByte(peer, index) << 8) | peekByte(peer, index + 1)
}

function readUInt64(peer: Peer, index: number): bigint {
  let value = 0n
  for (let i = 0; i < 8; i++) {
    value = (value << 8n) | BigInt(peekByte(peer, index + i))
  }
  return value
}

function unmaskInPlace(payload: Buffer, mask: Buffer) {
  for (let i = 0; i < payload.length; i++) {
    payload[i] ^= mask[i & 3]
  }
}

function validCloseCode(code: number): boolean {
  if (code < 1000 || code > 4999) return false
  if (code === 1004 || code === 1005 || code === 1006 || code === 1015) return false
  if (code >= 1016 && code <= 2999) return false
  return true
}

function parseProxies(list: string[]): BlockList {
  const out = new BlockList()
  for (const item of list) {
    const [ip, bits] = item.split('/')
    const family = isIP(ip)
    const max = family === 4 ? 32 : 128
    const prefix = bits === undefined ? max : Number(bits)
    if (!family || !Number.isInteger(prefix) || prefix < 0 || prefix > max) {
      throw new Error(`Proxy confiável inválido: ${item}`)
    }
    out.addSubnet(ip, prefix, family === 4 ? 'ipv4' : 'ipv6')
  }
  return out
}

/** Endereço de quem conectou. O X-Forwarded-For só vale vindo do proxy, e só o último item, que é o que ele escreveu. */
function clientIp(req: IncomingMessage, proxies: BlockList): string {
  const plain = (ip: string) => ip.replace(/^::ffff:(?=\d+\.)/i, '')
  const direct = plain(req.socket.remoteAddress ?? '')
  const family = isIP(direct)
  if (!family) return 'desconhecido'
  let ip = direct
  if (proxies.check(direct, family === 4 ? 'ipv4' : 'ipv6')) {
    const header = req.headers['x-forwarded-for']
    const last = plain((Array.isArray(header) ? header.join(',') : header ?? '').split(',').pop()!.trim())
    if (isIP(last)) ip = last
  }
  if (isIP(ip) === 6) {
    // Uma casa recebe um /64 inteiro: conta como um endereço só.
    const [head, tail] = ip.toLowerCase().split('::')
    const left = head ? head.split(':') : []
    const right = tail ? tail.split(':') : []
    const groups = tail === undefined ? left : [...left, ...Array(Math.max(0, 8 - left.length - right.length)).fill('0'), ...right]
    return groups.slice(0, 4).map(g => g.replace(/^0+(?=.)/, '')).join(':') + '::/64'
  }
  return ip
}

type Visitor = { open: number; asked: number; askedFrom: number; failures: number; blockedUntil: number }

export function attachWearPhoneRelay(server: HttpServer, options: WearPhoneRelayOptions = {}) {
  const enabled = options.enabled !== false
  const maxRooms = options.maxRooms ?? DEFAULT_MAX_ROOMS
  const maxPayloadBytes = options.maxPayloadBytes ?? DEFAULT_MAX_PAYLOAD
  const pingIntervalMs = options.pingIntervalMs ?? DEFAULT_PING_INTERVAL_MS

  if (!Number.isInteger(maxRooms) || maxRooms < 1) {
    throw new Error('WEARPHONE_MAX_ROOMS inválido.')
  }
  if (!Number.isInteger(maxPayloadBytes) || maxPayloadBytes < 1024) {
    throw new Error('maxPayloadBytes inválido.')
  }
  if (!Number.isInteger(pingIntervalMs) || pingIntervalMs < 100) {
    throw new Error('pingIntervalMs inválido.')
  }

  let expectedTokenHash: Buffer | undefined
  if (options.tokenHash !== undefined && options.tokenHash !== '') {
    if (typeof options.tokenHash !== 'string' || !TOKEN_HASH_RE.test(options.tokenHash)) {
      throw new Error('WEARPHONE_TOKEN_HASH deve ser um SHA-256 hex de 64 caracteres.')
    }
    expectedTokenHash = Buffer.from(options.tokenHash.toLowerCase(), 'hex')
  }
  if (enabled && !expectedTokenHash && options.allowNoToken !== true) {
    throw new Error('Defina WEARPHONE_TOKEN_HASH: sem senha, qualquer pessoa usaria este servidor.')
  }

  const proxies = parseProxies(options.trustedProxies ?? [])
  const maxFailures = options.maxFailures ?? DEFAULT_MAX_FAILURES
  const blockMs = options.blockMs ?? DEFAULT_BLOCK_MS
  const maxPerMinute = options.maxPerMinute ?? DEFAULT_MAX_PER_MINUTE
  const maxPerIp = options.maxPerIp ?? DEFAULT_MAX_PER_IP
  const busyMs = options.busyMs ?? DEFAULT_BUSY_MS
  const visitors = new Map<string, Visitor>()

  function visitor(ip: string, now: number): Visitor | null {
    let v = visitors.get(ip)
    if (!v) {
      if (visitors.size >= MAX_TRACKED_IPS) sweepVisitors(now)
      if (visitors.size >= MAX_TRACKED_IPS) return null
      v = { open: 0, asked: 0, askedFrom: now, failures: 0, blockedUntil: 0 }
      visitors.set(ip, v)
    }
    if (now - v.askedFrom >= 60_000) {
      v.asked = 0
      v.askedFrom = now
      if (v.blockedUntil <= now) v.failures = 0
    }
    return v
  }

  function sweepVisitors(now: number) {
    for (const [ip, v] of visitors) {
      if (v.open === 0 && v.blockedUntil <= now && now - v.askedFrom >= 60_000) visitors.delete(ip)
    }
  }

  const rooms = new Map<string, Room>()

  /** Entrega ao par, ou guarda o pouco que chega antes dele. Com o destino lento, para de ler da origem. */
  function forward(peer: Peer, payload: Buffer) {
    peer.lastData = Date.now()
    const other = rooms.get(peer.room)?.[peer.role === 'phone' ? 'watch' : 'phone']
    if (!other || other.closed) {
      if (peer.earlyBytes + payload.length > MAX_EARLY) return
      peer.early.push(Buffer.from(payload))
      peer.earlyBytes += payload.length
      return
    }
    peer.linked = true
    other.linked = true
    writeFrame(other.socket, 0x2, payload)
    // Descartar um pedaço quebraria a cifra dos dois lados: segura a origem até o destino esvaziar.
    if (other.socket.writableLength > BACKPRESSURE && !peer.socket.isPaused()) {
      peer.socket.pause()
      const resume = () => {
        other.socket.off('drain', resume)
        other.socket.off('close', resume)
        peer.awaitingPong = false
        if (!peer.socket.destroyed) peer.socket.resume()
      }
      other.socket.on('drain', resume)
      other.socket.on('close', resume)
    }
  }

  /** O par acabou de chegar: entrega o que [peer] mandou antes. */
  function flushEarly(peer: Peer) {
    const early = peer.early
    peer.early = []
    peer.earlyBytes = 0
    for (const chunk of early) forward(peer, chunk)
  }

  function detachPeer(peer: Peer, notifyOther: boolean) {
    const room = rooms.get(peer.room)
    if (!room || room[peer.role] !== peer) return
    room[peer.role] = undefined
    if (notifyOther) {
      const otherRole: WearPhoneRole = peer.role === 'phone' ? 'watch' : 'phone'
      const other = room[otherRole]
      // Quem ainda não falou com este continua esperando outro, sem reconectar à toa.
      if (other?.linked) {
        room[otherRole] = undefined
        closePeer(other, 1000, 'Peer disconnected')
      }
    }
    if (!room.phone && !room.watch) {
      rooms.delete(peer.room)
    }
  }

  function failPeer(peer: Peer, code: number, reason: string) {
    detachPeer(peer, true)
    closePeer(peer, code, reason)
  }

  function processFrames(peer: Peer) {
    while (!peer.closed && peer.buffered >= 2) {
      const b0 = peekByte(peer, 0)
      const b1 = peekByte(peer, 1)
      const fin = (b0 & 0x80) !== 0
      const rsv = b0 & 0x70
      const opcode = b0 & 0x0f
      const masked = (b1 & 0x80) !== 0
      const len7 = b1 & 0x7f

      if (rsv !== 0) {
        failPeer(peer, 1002, 'Reserved bits must be zero')
        return
      }

      const extLenBytes = len7 === 126 ? 2 : len7 === 127 ? 8 : 0
      const maskBytes = masked ? 4 : 0
      const headerLen = 2 + extLenBytes + maskBytes
      if (peer.buffered < headerLen) return

      let payloadLen: number
      if (len7 < 126) {
        payloadLen = len7
      } else if (len7 === 126) {
        payloadLen = readUInt16(peer, 2)
      } else {
        const bigLen = readUInt64(peer, 2)
        if (bigLen > 0x7fffffffffffffffn) {
          failPeer(peer, 1002, 'Invalid 64-bit payload length')
          return
        }
        if (bigLen > BigInt(maxPayloadBytes)) {
          failPeer(peer, 1009, 'Payload too large')
          return
        }
        payloadLen = Number(bigLen)
      }

      const isControl = opcode >= 0x8
      if (isControl) {
        if (!fin || payloadLen > 125) {
          failPeer(peer, 1002, 'Invalid control frame')
          return
        }
        if (opcode !== 0x8 && opcode !== 0x9 && opcode !== 0xa) {
          failPeer(peer, 1002, 'Unsupported control opcode')
          return
        }
      } else {
        if (opcode !== 0x0 && opcode !== 0x1 && opcode !== 0x2) {
          failPeer(peer, 1002, 'Unsupported data opcode')
          return
        }
        if (payloadLen > maxPayloadBytes) {
          failPeer(peer, 1009, 'Payload too large')
          return
        }
      }

      if (peer.buffered < headerLen + payloadLen) return

      consumeBytes(peer, 2 + extLenBytes)
      const mask = masked ? consumeBytes(peer, 4) : null
      let payload = consumeBytes(peer, payloadLen)
      if (mask) {
        payload = Buffer.from(payload)
        unmaskInPlace(payload, mask)
      }

      peer.awaitingPong = false

      if (opcode === 0x9) {
        writeFrame(peer.socket, 0xa, payload)
        continue
      }
      if (opcode === 0xa) {
        continue
      }
      if (opcode === 0x8) {
        if (payload.length === 1) {
          failPeer(peer, 1002, 'Invalid close frame')
          return
        }
        const rawCode = payload.length >= 2 ? payload.readUInt16BE(0) : 1000
        const replyCode = validCloseCode(rawCode) ? rawCode : 1000
        detachPeer(peer, true)
        closePeer(peer, replyCode)
        return
      }
      if (opcode === 0x1) {
        failPeer(peer, 1003, 'Only binary frames are supported')
        return
      }

      if (opcode === 0x2) {
        if (peer.fragments !== null) {
          failPeer(peer, 1002, 'Unexpected binary frame during fragmentation')
          return
        }
        if (fin) {
          forward(peer, payload)
        } else {
          peer.fragments = [payload]
          peer.fragmentBytes = payload.length
        }
        continue
      }

      if (peer.fragments === null) {
        failPeer(peer, 1002, 'Unexpected continuation frame')
        return
      }
      if (peer.fragmentBytes + payload.length > maxPayloadBytes) {
        failPeer(peer, 1009, 'Fragmented payload too large')
        return
      }
      peer.fragments.push(payload)
      peer.fragmentBytes += payload.length
      if (fin) {
        const assembled = Buffer.concat(peer.fragments, peer.fragmentBytes)
        peer.fragments = null
        peer.fragmentBytes = 0
        forward(peer, assembled)
      }
    }
  }

  const keepalive = setInterval(() => {
    sweepVisitors(Date.now())
    for (const room of rooms.values()) {
      for (const role of ['phone', 'watch'] as const) {
        const peer = room[role]
        if (!peer || peer.closed || peer.socket.isPaused()) continue
        if (peer.awaitingPong) {
          failPeer(peer, 1001, 'Keepalive timeout')
          continue
        }
        peer.awaitingPong = true
        try {
          writeFrame(peer.socket, 0x9, Buffer.alloc(0))
        } catch {
          failPeer(peer, 1001, 'Keepalive failed')
        }
      }
    }
  }, pingIntervalMs)
  keepalive.unref()

  server.once('close', () => {
    clearInterval(keepalive)
    for (const room of rooms.values()) {
      if (room.phone) closePeer(room.phone, 1001, 'Server shutting down')
      if (room.watch) closePeer(room.watch, 1001, 'Server shutting down')
    }
    rooms.clear()
  })

  server.on('upgrade', (req: IncomingMessage, socket: Duplex, head: Buffer) => {
    let url: URL
    try {
      url = new URL(req.url ?? '/', 'http://wearphone.invalid')
    } catch {
      rejectHttp(socket, 400, 'Bad Request')
      return
    }

    if (url.pathname !== WEARPHONE_PATH) {
      if (server.listenerCount('upgrade') === 1) {
        rejectHttp(socket, 404, 'Not Found')
      }
      return
    }

    if (!enabled) {
      rejectHttp(socket, 404, 'Not Found')
      return
    }

    if (req.method !== 'GET') {
      rejectHttp(socket, 405, 'Method Not Allowed')
      return
    }

    const upgrade = req.headers.upgrade
    const wsKey = req.headers['sec-websocket-key']
    if (
      typeof upgrade !== 'string' ||
      upgrade.toLowerCase() !== 'websocket' ||
      typeof wsKey !== 'string' ||
      !wsKey.trim()
    ) {
      rejectHttp(socket, 400, 'Bad Request')
      return
    }

    const now = Date.now()
    const from = visitor(clientIp(req, proxies), now)
    const retry = (ms: number) => `Retry-After: ${Math.max(1, Math.ceil(ms / 1000))}\r\n`
    if (!from || from.blockedUntil > now) {
      rejectHttp(socket, 429, 'Too Many Requests', retry(from ? from.blockedUntil - now : blockMs))
      return
    }
    if (++from.asked > maxPerMinute || from.open >= maxPerIp) {
      rejectHttp(socket, 429, 'Too Many Requests', retry(from.askedFrom + 60_000 - now))
      return
    }

    if (expectedTokenHash) {
      const auth = req.headers.authorization
      // Só pelo cabeçalho: endereço vai parar em log de proxy.
      const candidate = typeof auth === 'string' && auth.startsWith('Bearer ') ? auth.slice(7).trim() : ''
      if (!candidate) {
        rejectHttp(socket, 401, 'Unauthorized')
        return
      }
      const candidateHash = createHash('sha256').update(candidate).digest()
      if (!timingSafeEqual(candidateHash, expectedTokenHash)) {
        if (++from.failures >= maxFailures) {
          from.failures = 0
          from.blockedUntil = now + blockMs
        }
        rejectHttp(socket, 401, 'Unauthorized')
        return
      }
    }

    const role = url.searchParams.get('role')
    const rawRoom = url.searchParams.get('room')
    if ((role !== 'phone' && role !== 'watch') || !rawRoom || !ROOM_RE.test(rawRoom)) {
      rejectHttp(socket, 400, 'Bad Request')
      return
    }
    const roomId = rawRoom.toLowerCase()
    const rawId = url.searchParams.get('id') ?? ''
    const id = ID_RE.test(rawId) ? rawId : ''

    let room = rooms.get(roomId)
    if (!room) {
      if (rooms.size >= maxRooms) {
        rejectHttp(socket, 503, 'Service Unavailable')
        return
      }
      room = {}
      rooms.set(roomId, room)
    }

    // Outro relógio em uso fica com o lugar. O mesmo aparelho, ou um que parou de falar, é trocado: rede que mudou.
    const current = room[role]
    if (role === 'watch' && current && !current.closed && now - current.lastData < busyMs && (!id || id !== current.id)) {
      rejectHttp(socket, 409, 'Conflict', retry(busyMs))
      return
    }

    const accept = createHash('sha1').update(wsKey.trim() + WS_GUID).digest('base64')
    if (socket instanceof Socket) {
      socket.setNoDelay(true)
      socket.setTimeout(0)
    }

    socket.write(
      'HTTP/1.1 101 Switching Protocols\r\n' +
      'Upgrade: websocket\r\n' +
      'Connection: Upgrade\r\n' +
      `Sec-WebSocket-Accept: ${accept}\r\n` +
      '\r\n',
    )

    const peer: Peer = {
      role,
      room: roomId,
      socket,
      closed: false,
      awaitingPong: false,
      id,
      lastData: now,
      linked: false,
      early: [],
      earlyBytes: 0,
      chunks: [],
      buffered: 0,
      offset: 0,
      fragments: null,
      fragmentBytes: 0,
    }

    from.open++
    socket.once('close', () => { from.open-- })

    const previous = room[role]
    if (previous) {
      // Quem falava com o anterior tem a cifra da conexão antiga: fecha também, e os dois recomeçam juntos.
      detachPeer(previous, true)
      closePeer(previous, 1000, 'Replaced by new connection')
      rooms.set(roomId, room)
    }
    room[role] = peer
    const waiting = room[role === 'phone' ? 'watch' : 'phone']
    if (waiting && !waiting.closed) flushEarly(waiting)

    const feed = (chunk: Buffer) => {
      if (peer.closed || chunk.length === 0) return
      peer.chunks.push(chunk)
      peer.buffered += chunk.length
      processFrames(peer)
    }

    socket.on('data', feed)
    socket.on('end', () => {
      detachPeer(peer, true)
      peer.closed = true
      if (socket.writable && !socket.destroyed) socket.end()
      else socket.destroy()
    })
    socket.on('close', () => {
      detachPeer(peer, true)
      peer.closed = true
    })
    socket.on('error', () => {
      detachPeer(peer, true)
      peer.closed = true
    })

    if (head.length > 0) {
      feed(head)
    }
  })
}

export function createWearPhoneServer(options: WearPhoneRelayOptions = {}): HttpServer {
  const server = createServer((req, res) => {
    const path = new URL(req.url ?? '/', 'http://wearphone.invalid').pathname
    if (req.method === 'GET' && path === '/health') {
      res.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Cache-Control': 'no-store',
      })
      res.end('{"ok":true}')
      return
    }
    res.writeHead(404, {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
    })
    res.end('{"error":"Not found."}')
  })
  server.requestTimeout = 30_000
  attachWearPhoneRelay(server, options)
  return server
}

function isMainModule(): boolean {
  const entry = process.argv[1]
  return Boolean(entry && import.meta.url === new URL(`file://${entry}`).href)
}

if (isMainModule()) {
  const port = Number(process.env.PORT ?? 8787)
  const bind = process.env.BIND ?? '0.0.0.0'
  const tokenHash = process.env.WEARPHONE_TOKEN_HASH?.trim() || undefined
  const allowNoToken = process.env.WEARPHONE_DEV_NO_TOKEN === '1'
  const trustedProxies = (process.env.WEARPHONE_TRUSTED_PROXIES ?? '').split(',').map(s => s.trim()).filter(Boolean)
  const maxRooms = Number(process.env.WEARPHONE_MAX_ROOMS ?? DEFAULT_MAX_ROOMS)

  if (!Number.isSafeInteger(port) || port < 1 || port > 65_535) {
    console.error('PORT inválido.')
    process.exit(1)
  }

  let server: HttpServer
  try {
    server = createWearPhoneServer({ tokenHash, allowNoToken, maxRooms, trustedProxies })
  } catch (error) {
    console.error((error as Error).message)
    process.exit(1)
  }
  if (!tokenHash) console.warn('Sem senha (WEARPHONE_DEV_NO_TOKEN=1): use só em desenvolvimento.')
  server.listen(port, bind, () => {
    console.log(`Relay do Wear Remote Phone escutando em ${bind}:${port} (/wearphone/ws)`)
  })

  for (const signal of ['SIGTERM', 'SIGINT'] as const) {
    process.once(signal, () => {
      server.closeAllConnections()
      server.close(() => process.exit(0))
      setTimeout(() => process.exit(0), 1000).unref()
    })
  }
}
