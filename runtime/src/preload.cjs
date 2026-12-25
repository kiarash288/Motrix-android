'use strict'
// Loaded with `node --require` before the Motrix server. It supplies the parts
// of a normal Linux system that Android does not have.
const childProcess = require('node:child_process')
const dns = require('node:dns')
const fs = require('node:fs')
const Module = require('node:module')
const net = require('node:net')
const os = require('node:os')
const path = require('node:path')
const { promisify } = require('node:util')

const DNS_SERVER = process.env.MOTRIX_ANDROID_DNS // 127.0.0.1:<port>
const NETWORK_FILE = process.env.MOTRIX_ANDROID_NETWORK_FILE
const LOADER = process.env.MOTRIX_ANDROID_LOADER
const LIBRARY_PATH = process.env.MOTRIX_ANDROID_LIBRARY_PATH
const SHIM = process.env.MOTRIX_ANDROID_SHIM
const NODE = process.env.MOTRIX_ANDROID_NODE // starts Node for other programs
const LISTEN_LAN = process.env.MOTRIX_ANDROID_LAN === '1'

// Android only unpacks native code named lib*.so, so the addon has that name.
Module._extensions['.so'] = Module._extensions['.node']

// ── Name resolution ─────────────────────────────────────────────────────────
// The app forwards DNS for the active network on a loopback port. shim.c sends
// getaddrinfo there; this covers Node's own resolver.
if (DNS_SERVER) {
  dns.setServers([DNS_SERVER])
}

// ── Network interfaces ──────────────────────────────────────────────────────
// Netlink can be refused to apps. The app keeps the current addresses in a file.
const systemInterfaces = os.networkInterfaces
os.networkInterfaces = () => {
  try {
    return systemInterfaces()
  } catch (error) {
    try {
      return JSON.parse(fs.readFileSync(NETWORK_FILE, 'utf8')).interfaces ?? {}
    } catch {
      throw error
    }
  }
}

// ── Listeners ───────────────────────────────────────────────────────────────
// The web server binds every interface. Keep it on the phone unless the user
// turned on access from the local network.
if (!LISTEN_LAN) {
  const listen = net.Server.prototype.listen
  net.Server.prototype.listen = function (...args) {
    const [first] = args
    if (first && typeof first === 'object' && (first.host === '0.0.0.0' || first.host === '::')) {
      args[0] = { ...first, host: '127.0.0.1' }
    } else if (typeof args[1] === 'string' && (args[1] === '0.0.0.0' || args[1] === '::')) {
      args[1] = '127.0.0.1'
    }
    return listen.apply(this, args)
  }
}

// ── Child processes ─────────────────────────────────────────────────────────
/** The ELF interpreter of a file, '' for a static program, null for no ELF. */
function elfInterpreter(file) {
  let fd
  try {
    fd = fs.openSync(file, 'r')
    const header = Buffer.alloc(64)
    if (fs.readSync(fd, header, 0, 64, 0) < 64 || header.readUInt32BE(0) !== 0x7f454c46 || header[4] !== 2) return null
    const offset = Number(header.readBigUInt64LE(32))
    const size = header.readUInt16LE(54)
    const count = header.readUInt16LE(56)
    const table = Buffer.alloc(size * count)
    fs.readSync(fd, table, 0, table.length, offset)
    for (let i = 0; i < count; i++) {
      if (table.readUInt32LE(i * size) !== 3) continue // PT_INTERP
      const text = Buffer.alloc(Number(table.readBigUInt64LE(i * size + 32)))
      fs.readSync(fd, text, 0, text.length, Number(table.readBigUInt64LE(i * size + 8)))
      return text.toString('utf8').replace(/\0.*$/s, '')
    }
    return ''
  } catch {
    return null
  } finally {
    if (fd !== undefined) fs.closeSync(fd)
  }
}

function locate(command, env) {
  if (command.includes('/')) return command
  for (const dir of (env?.PATH ?? process.env.PATH ?? '').split(':')) {
    const candidate = path.join(dir, command)
    if (dir && fs.existsSync(candidate)) return candidate
  }
  return null
}

/** Returns the command to run on Android for a command meant for Linux. */
function rewrite(command, args, options = {}) {
  const same = [command, args, options]
  if (typeof command !== 'string' || options.shell) return same
  const file = locate(command, options.env)
  if (!file) return same
  if (file === process.env.MOTRIX_ARIA2_BIN && args.some((a) => a.startsWith('--enable-rpc'))) {
    // The engine is a static program: only c-ares can be told where to ask.
    const kept = args.filter((a) => !a.startsWith('--async-dns'))
    return [file, DNS_SERVER ? [...kept, '--async-dns=true', `--async-dns-server=${DNS_SERVER}`] : args, options]
  }
  // Programs for Alpine Linux name a loader that Android does not have.
  if (!LOADER || !/\/ld-musl-/.test(elfInterpreter(file) ?? '')) return same
  const env = { ...(options.env ?? process.env) }
  for (const key of Object.keys(process.env)) if (key.startsWith('MOTRIX_ANDROID_')) env[key] = process.env[key]
  if (SHIM) env.LD_PRELOAD = SHIM
  // YouTube needs a JavaScript runtime, and yt-dlp ignores its settings file.
  const extra = NODE && /^yt-dlp/.test(path.basename(file)) ? ['--js-runtimes', `node:${NODE}`] : []
  return [LOADER, ['--library-path', LIBRARY_PATH ?? '', '--argv0', file, file, ...extra, ...args], { ...options, env }]
}

const spawn = childProcess.spawn
childProcess.spawn = function (command, args, options) {
  if (!Array.isArray(args)) {
    options = args
    args = []
  }
  return spawn.apply(this, rewrite(command, args, options))
}
const execFile = childProcess.execFile
const execFileArguments = ([command, ...rest]) => {
  const args = Array.isArray(rest[0]) ? rest.shift() : []
  const options = rest[0] && typeof rest[0] === 'object' ? rest.shift() : undefined
  return [...rewrite(command, args, options), ...rest.filter((r) => typeof r === 'function')]
}
childProcess.execFile = Object.assign((...all) => execFile(...execFileArguments(all)), {
  [promisify.custom]: (...all) => execFile[promisify.custom](...execFileArguments(all)),
})

// The app closes our stdin when it dies, so the server never outlives it.
if (process.env.MOTRIX_ANDROID_WATCH_STDIN === '1' && require('node:worker_threads').isMainThread) {
  const stop = () => process.kill(process.pid, 'SIGTERM')
  process.stdin.on('end', stop).on('error', stop).resume()
  process.stdin.unref?.()
}

Module.syncBuiltinESMExports()
module.exports = { elfInterpreter, rewrite }
