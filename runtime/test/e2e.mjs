// Runs the packaged Motrix server the way the Android app does: musl loader,
// Android-like system call filter, Android-like shared storage, no resolv.conf.
// usage: node e2e.mjs <x86_64|arm64-v8a> [androidfs binary]   after runtime/build.mjs
// ROUTE=<gateway>,<address> tests port mapping with a router on that network.
// CLOSE=1 also waits a minute for "Close Motrix after all downloads finish".
// The other processor type needs qemu-user with binfmt and runs without the
// filter and the torrent.
import { execFileSync, spawn } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import dgram from 'node:dgram'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'

const [abi, androidfs] = process.argv.slice(2)
const emulated = abi !== { x64: 'x86_64', arm64: 'arm64-v8a' }[process.arch]
const here = import.meta.dirname
const built = path.resolve(here, '../../app/build/runtime')
const native = (name) => path.join(built, 'jniLibs', abi, name)
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'motrix-e2e-'))
const dir = (name) => { const p = path.join(work, name); fs.mkdirSync(p, { recursive: true }); return p }
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const until = async (what, fn, ms = emulated ? 90000 : 30000) => {
  for (const end = Date.now() + ms; Date.now() < end; await sleep(250)) {
    const value = await fn().catch(() => null)
    if (value) return value
  }
  throw new Error(`timed out: ${what}`)
}
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'ok  ' : 'FAIL'} ${name} ${detail}`)
  if (!ok) process.exitCode = 1
}

// A DNS server that knows one name.
const dnsServer = dgram.createSocket('udp4')
dnsServer.on('message', (q, from) => {
  const end = q.indexOf(0, 12) + 5
  const name = []
  for (let i = 12; q[i]; i += q[i] + 1) name.push(q.toString('latin1', i + 1, i + 1 + q[i]))
  const known = name.join('.').toLowerCase() === 'files.test'
  const answer = known && q.readUInt16BE(end - 4) === 1
  const head = Buffer.from(q.subarray(0, end))
  head.writeUInt16BE(known ? 0x8180 : 0x8183, 2)
  head.writeUInt16BE(answer ? 1 : 0, 6)
  head.fill(0, 8, 12)
  const record = Buffer.from([0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 30, 0, 4, 127, 0, 0, 1])
  dnsServer.send(answer ? Buffer.concat([head, record]) : head, from.port, from.address)
})
await new Promise((r) => dnsServer.bind(0, '127.0.0.1', r))

const body = randomBytes(9 * 1024 * 1024)
const files = http.createServer((req, res) => {
  const range = /bytes=(\d+)-(\d*)/.exec(req.headers.range ?? '')
  const from = range ? Number(range[1]) : 0
  const to = range?.[2] ? Number(range[2]) : body.length - 1
  res.writeHead(range ? 206 : 200, {
    'accept-ranges': 'bytes', 'content-type': 'application/octet-stream', 'content-length': to - from + 1,
    ...(range ? { 'content-range': `bytes ${from}-${to}/${body.length}` } : {}),
  })
  res.end(req.method === 'HEAD' ? undefined : body.subarray(from, to + 1))
})
await new Promise((r) => files.listen(0, '127.0.0.1', r))

const shared = dir('shared')
let mount
if (androidfs) {
  mount = spawn(androidfs, ['-f', '-o', 'default_permissions', shared], { env: { ...process.env, BACKING_DIR: dir('backing') }, stdio: 'inherit' })
  await until('mount', async () => fs.statSync(shared).mode & 0o2000)
}
const saveDir = path.join(shared, 'Motrix')
fs.mkdirSync(saveDir)

const PORT = 18090
const token = randomBytes(24).toString('hex')
const libs = dir('libs')
fs.symlinkSync(native('libstdcxx.so'), path.join(libs, 'libstdc++.so.6'))
fs.symlinkSync(native('libgcc.so'), path.join(libs, 'libgcc_s.so.1'))
fs.symlinkSync(native('libzlib.so'), path.join(libs, 'libz.so.1'))
// yt-dlp only accepts a loader whose file name starts with "ld-".
const loader = path.join(libs, abi === 'x86_64' ? 'ld-musl-x86_64.so.1' : 'ld-musl-aarch64.so.1')
fs.copyFileSync(native('libmusl.so'), loader)
const shim = native('libshim.so')
const app = dir('app')
execFileSync('unzip', ['-q', path.join(built, 'assets/runtime.zip'), '-d', app])
const sqlite = abi === 'x86_64' ? 'linuxmusl-x64.node' : 'linuxmusl-arm64.node'
fs.symlinkSync(native('libbettersqlite3.so'), path.join(app, 'node_modules/better-sqlite3/prebuilds', sqlite))
const filter = emulated ? [] : ['python3', path.join(here, 'seccomp_exec.py')]
const env = {
  HOME: dir('home'), PATH: dir('bin'), LANG: 'fa', NODE_ENV: 'production', UV_USE_IO_URING: '0',
  MOTRIX_DATA_DIR: dir('data'), MOTRIX_TEMP_DIR: dir('data/tmp'), MOTRIX_PLUGIN_DIR: path.join(work, 'data/plugins'),
  MOTRIX_EXTRA_DIR: `${app}/extra`, MOTRIX_ARIA2_BIN: native('libaria2c.so'),
  MOTRIX_FINALIZE_FS_BIN: native('libfinalizefs.so'),
  MOTRIX_DEFAULT_SAVE_DIR: saveDir, MOTRIX_ALLOWED_SAVE_DIRS: shared,
  MOTRIX_RENDERER_DIR: `${app}/dist/renderer-web`, MOTRIX_BUILTIN_PLUGIN_DIR: `${app}/builtin-plugins`,
  MOTRIX_OPERATOR_TOKEN: token, MOTRIX_HOST_LANGUAGE: 'fa', PORT: String(PORT),
  MOTRIX_MDXP_PORT: '16801', MOTRIX_REMOTE_EXTENSION_ENABLED: 'true',
  MOTRIX_REMOTE_EXTENSION_PUBLIC_URL: 'ws://127.0.0.1:16801', MOTRIX_ALLOW_INSECURE_OPERATOR_HTTP: 'true',
  MOTRIX_ANDROID_DNS: `127.0.0.1:${dnsServer.address().port}`,
  MOTRIX_ANDROID_LOADER: loader, MOTRIX_ANDROID_LIBRARY_PATH: libs, MOTRIX_ANDROID_SHIM: shim,
  MOTRIX_ANDROID_NODE: path.join(work, 'bin/node'), MOTRIX_ANDROID_NODE_BINARY: native('libnode.so'),
  MOTRIX_ANDROID_WATCH_STDIN: '1', PYTHONPATH: process.env.PYTHONPATH ?? '',
}
fs.symlinkSync(native('liblauncher.so'), path.join(work, 'bin/node'))
const [gateway, address] = process.env.ROUTE?.split(',') ?? []
env.MOTRIX_ANDROID_NETWORK_FILE = path.join(work, 'network.json')
const proxy = { protocol: 'http', host: '10.0.0.9', port: 3128, bypass: ['*.local'] }
fs.writeFileSync(env.MOTRIX_ANDROID_NETWORK_FILE, JSON.stringify({ interfaces: {}, proxy, ...(gateway && { route: { gateway, address } }) }))
const log = fs.openSync(path.join(work, 'server.log'), 'w')
const [command, ...args] = [
  ...filter, loader, '--library-path', libs, '--preload', shim,
  native('libnode.so'), '--require', path.join(app, 'preload.cjs'), `${app}/dist/server/index.mjs`,
]
const server = spawn(command, args, { env: { ...env, PATH: process.env.PATH }, stdio: ['pipe', log, log] })
const exited = new Promise((r) => server.on('exit', (code, signal) => r({ code, signal })))

const origin = `http://127.0.0.1:${PORT}`
const rpc = async (kind, name, ...args) => {
  const res = await fetch(`${origin}/rpc/${kind}/${encodeURIComponent(`${kind}:${name}`)}`, {
    method: 'POST', headers: { 'content-type': 'application/json', authorization: `Bearer ${token}` }, body: JSON.stringify({ args }),
  })
  const text = await res.text()
  if (!res.ok) throw new Error(`${name}: ${res.status} ${text}`)
  return text ? JSON.parse(text) : null
}

// A small swarm on this computer: a tracker, and the same engine as the seeder.
const torrent = async () => {
  const bencode = (v) => Buffer.isBuffer(v) ? Buffer.concat([Buffer.from(`${v.length}:`), v])
    : typeof v === 'string' ? bencode(Buffer.from(v))
    : typeof v === 'number' ? Buffer.from(`i${v}e`)
    : Buffer.concat([Buffer.from('d'), ...Object.keys(v).sort().flatMap((k) => [bencode(k), bencode(v[k])]), Buffer.from('e')])
  const seedPort = 18095
  const peer = Buffer.from([127, 0, 0, 1, seedPort >> 8, seedPort & 255])
  const tracker = http.createServer((_, res) => res.end(bencode({ interval: 60, peers: peer })))
  await new Promise((r) => tracker.listen(0, '127.0.0.1', r))
  const size = 256 * 1024
  const pieces = []
  for (let i = 0; i < body.length; i += size) pieces.push(createHash('sha1').update(body.subarray(i, i + size)).digest())
  const meta = bencode({
    announce: `http://127.0.0.1:${tracker.address().port}/announce`,
    info: { length: body.length, name: 'sample-torrent.bin', 'piece length': size, pieces: Buffer.concat(pieces) },
  })
  const seed = dir('seed')
  fs.writeFileSync(path.join(seed, 'sample-torrent.bin'), body)
  fs.writeFileSync(path.join(work, 'sample.torrent'), meta)
  const seeder = spawn(native('libaria2c.so'), [
    `--dir=${seed}`, `--listen-port=${seedPort}`, '--check-integrity=true', '--seed-ratio=0.0', '--enable-dht=false',
    '--no-conf=true', path.join(work, 'sample.torrent'),
  ], { stdio: 'ignore' })
  try {
    const before = new Set((await rpc('query', 'listTasks')).map((t) => t.id))
    const made = await rpc('command', 'createTask', {
      type: 'bt', payload: { kind: 'torrent-base64', base64: meta.toString('base64') }, saveDir, selectedFiles: [0],
    })
    if (process.env.VERBOSE) console.log(JSON.stringify(made).slice(0, 600))
    const file = path.join(saveDir, 'sample-torrent.bin')
    await until('torrent', async () => {
      const task = (await rpc('query', 'listTasks')).find((t) => !before.has(t.id))
      if (process.env.VERBOSE) console.log(task?.status, task?.errorMessage ?? '')
      return fs.existsSync(file) && fs.readFileSync(file).equals(body)
    })
    check('torrent finishes', true)
  } finally {
    seeder.kill()
    tracker.close()
  }
}
// What the app hears from the server.
const heard = []
const hear = (channel) => heard.filter((e) => e.channel === channel).map((e) => e.args[0])
const listen = () => new Promise((resolve, reject) => {
  const socket = new WebSocket(`${origin.replace('http', 'ws')}/rpc/events`, { headers: { authorization: `Bearer ${token}`, origin } })
  socket.onmessage = ({ data }) => heard.push(JSON.parse(data))
  socket.onopen = resolve
  socket.onerror = () => reject(new Error('event connection failed'))
})
const add = async (url) => {
  const before = new Set((await rpc('query', 'listTasks')).map((t) => t.id))
  const made = await rpc('command', 'createTask', { type: 'http', uris: [url], saveDir })
  if (process.env.VERBOSE) console.log(JSON.stringify(made).slice(0, 600))
  return until('download', async () => {
    const task = (await rpc('query', 'listTasks')).find((t) => !before.has(t.id))
    return ['completed', 'error'].includes(task?.status) && task
  })
}
try {
  const started = Date.now()
  const health = await until('server', async () => {
    const h = await (await fetch(`${origin}/healthz`)).json()
    return h.engine?.state === 'ready' && h
  })
  check('server and engine start', health.ok, `${Date.now() - started} ms`)
  await listen()
  const url = `http://files.test:${files.address().port}/sample.bin`
  for (const round of [1, 2]) {
    const done = await add(url)
    const hash = (b) => createHash('sha256').update(b).digest('hex')
    const file = done.finalPath || done.diskPath
    check(`download ${round} finishes`, done.status === 'completed' && hash(fs.readFileSync(file)) === hash(body), `${path.basename(file ?? '')} ${done.errorMessage ?? ''}`)
  }
  const before = await rpc('query', 'getSettings')
  await rpc('command', 'updateSettings', { engine: { dnsMode: 'engine' }, app: { checkForUpdatesOnLaunch: false } })
  const after = await rpc('query', 'getSettings')
  check('settings from the app are kept', after.engine.dnsMode === 'engine' && after.app.language === before.app.language && Number.isInteger(after.engine.listenPort) && typeof after.nat?.enabled === 'boolean')
  // Notifications: the phone hears of every download and which ones to show.
  const notice = (n) => until(`notification ${n}`, async () => hear('event:androidNotification').filter((x) => x.kind === 'task-complete')[n - 1])
  const shown = (await notice(1)).show && (await notice(2)).show
  await rpc('command', 'updateSettings', { app: { notifyOnComplete: true, notifyInAppOnComplete: false } })
  await add(url)
  const phoneOnly = (await notice(3)).show
  await rpc('command', 'updateSettings', { app: { notifyOnComplete: false, notifyInAppOnComplete: true } })
  await add(url)
  check('notifications follow the settings', shown && phoneOnly && (await notice(4)).show === false)
  await rpc('command', 'updateSettings', { app: { notifyOnComplete: true } })
  check('proxy of the phone', JSON.stringify(await rpc('query', 'getSystemProxy')) === JSON.stringify(proxy))
  const update = await rpc('command', 'installBuiltinUpdate', { pluginId: 'motrix.url-resolver' }).catch((e) => e.message)
  check('built-in plugins can be updated', Boolean(update.networkError) || /builtin_entry_missing/.test(update), JSON.stringify(update))
  if (!emulated) await torrent()
  const nat = await rpc('query', 'getNatStatus')
  check('port mapping reports its state', typeof nat?.state === 'string', nat?.state)
  if (gateway) {
    const { activeMappings } = await until('port mapping', async () => {
      const status = await rpc('query', 'getNatStatus')
      return status.activeMappings.length === 2 && status
    })
    check('router opens both ports', true, activeMappings.map((m) => `${m.protocol} ${m.externalPort}`).join(', '))
  }
  const ytdlp = await rpc('query', 'getYtdlpInstallStatus')
  check('yt-dlp can be installed', ytdlp.supported === true)
  // What the browser extension asks first: on this phone, from a computer, and through a name of someone else.
  const discovery = (host) => new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: 16801, path: '/discovery', headers: { host } }, (res) => resolve(res.resume().statusCode)).on('error', reject)
  })
  const answers = await Promise.all(['127.0.0.1:16801', '192.168.1.50:16801', 'files.test:16801'].map(discovery))
  check('browser extensions find Motrix by address only', answers.join() === '200,200,403', answers.join())
  if (process.env.UI) {
    // The page inside the app: node ui.mjs with a stand-in for the phone.
    const ui = spawn(process.execPath, [path.join(here, 'ui.mjs'), origin, token, url], { stdio: 'inherit' })
    check('interface', (await new Promise((r) => ui.on('exit', r))) === 0)
  }
  // Close when finished: counts down after a new download, and can be stopped.
  const completion = (enabled) => rpc('command', 'setCompletionShutdown', { enabled })
  const chosen = await completion(true)
  await add(url)
  const closing = await until('countdown', async () => hear('event:completionShutdownChanged').find((x) => x.phase === 'countdown'))
  if (process.env.CLOSE) {
    const end = await Promise.race([exited, sleep(75000)])
    check('closes a minute after the last download', end?.code === 0, JSON.stringify(end))
  } else {
    check('closing after downloads can be stopped', ['waiting', 'countdown'].includes(chosen.phase) && closing.deadline > Date.now() && (await completion(false)).phase === 'off')
  }
  check('no temporary files stay', fs.readdirSync(saveDir).every((f) => /^sample/.test(f)), fs.readdirSync(saveDir).join(' '))
} catch (error) {
  check('run', false, error.message)
  console.log(fs.readFileSync(path.join(work, 'server.log'), 'utf8').split('\n').slice(-25).map((l) => l.slice(0, 700)).join('\n'))
} finally {
  server.stdin.end()
  const end = await Promise.race([exited, sleep(15000).then(() => null)])
  check('server stops when the app goes away', end?.code === 0, JSON.stringify(end))
  if (!end) server.kill('SIGKILL')
  if (mount) spawn('fusermount3', ['-uz', shared]).on('exit', () => process.exit())
  else process.exit()
}
