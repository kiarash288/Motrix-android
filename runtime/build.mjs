// Collects the native programs and the Motrix server that go into the APK.
//   node runtime/build.mjs [abi ...]        (default: arm64-v8a)
// The programs come from the official server image. The server and the web
// interface are built from the same release's source with the patches in
// runtime/patches, which add what upstream only offers in the desktop app.
// Needs: git, tar, zip, corepack, cargo with the musl targets, python3 with
// ziglang, and an llvm-strip. Output goes to app/build/runtime for Gradle.
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, readdirSync } from 'node:fs'
import { chmod, copyFile, cp, mkdir, readFile, rename, rm, writeFile } from 'node:fs/promises'
import path from 'node:path'

const here = import.meta.dirname
const lock = JSON.parse(await readFile(path.join(here, 'runtime.lock.json'), 'utf8'))
const cache = path.join(here, '.cache')
const output = path.join(here, '../app/build/runtime')
const abis = process.argv.slice(2).length ? process.argv.slice(2) : ['arm64-v8a']
const run = (command, args, options = {}) => execFileSync(command, args, { stdio: 'inherit', ...options })
await mkdir(cache, { recursive: true })

// ── Official server image, verified by digest ───────────────────────────────
let token
async function registry(kind, digest) {
  const file = path.join(cache, digest.replace(':', '-'))
  if (!existsSync(file)) {
    token ??= (await (await fetch(`https://auth.docker.io/token?service=registry.docker.io&scope=repository:${lock.image}:pull`)).json()).token
    const response = await fetch(`https://registry-1.docker.io/v2/${lock.image}/${kind}/${digest}`, {
      headers: { authorization: `Bearer ${token}`, accept: 'application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json' },
    })
    if (!response.ok) throw new Error(`${kind} ${digest}: HTTP ${response.status}`)
    await writeFile(`${file}.part`, Buffer.from(await response.arrayBuffer()))
    await rename(`${file}.part`, file)
  }
  const actual = `sha256:${createHash('sha256').update(await readFile(file)).digest('hex')}`
  if (actual !== digest) {
    await rm(file)
    throw new Error(`digest mismatch for ${digest}: ${actual}`)
  }
  return file
}

const WANTED = /^(app\/|usr\/local\/bin\/node$|lib\/ld-musl-|usr\/lib\/(libstdc\+\+|libgcc_s|libz)\.so)/
async function unpackImage(abi) {
  const root = path.join(cache, `root-${abi}`)
  const stamp = path.join(root, '.digest')
  const { manifest } = lock.abis[abi]
  if (existsSync(stamp) && (await readFile(stamp, 'utf8')) === manifest) return root
  await rm(root, { recursive: true, force: true })
  await mkdir(root, { recursive: true })
  const { layers } = JSON.parse(await readFile(await registry('manifests', manifest), 'utf8'))
  for (const layer of layers) {
    const file = await registry('blobs', layer.digest)
    const names = execFileSync('tar', ['tzf', file], { encoding: 'utf8', maxBuffer: 1 << 28 }).split('\n')
    const wanted = names.filter((name) => WANTED.test(name) && !name.endsWith('/'))
    if (wanted.length) run('tar', ['xzf', file, '-C', root, '--no-same-owner', '-T', '-'], { input: wanted.join('\n'), stdio: ['pipe', 'inherit', 'inherit'] })
  }
  await writeFile(stamp, manifest)
  return root
}

// ── Motrix source: server, web interface, file publisher and texts ──────────
const source = path.join(cache, `motrix-${lock.motrix.version}`)
const patches = readdirSync(path.join(here, 'patches')).sort().map((name) => path.join(here, 'patches', name))
const features = path.join(here, 'src/android-features.ts')
const texts = path.join(here, 'src/texts.json')
const recipe = createHash('sha256').update(lock.motrix.commit)
for (const file of [...patches, features, texts]) recipe.update(await readFile(file))
const wantedSource = recipe.digest('hex')
const sourceStamp = path.join(source, '.recipe')
if (!existsSync(sourceStamp) || (await readFile(sourceStamp, 'utf8')) !== wantedSource) {
  await rm(source, { recursive: true, force: true })
  run('git', ['clone', '--quiet', '--depth', '1', '--branch', lock.motrix.tag, lock.motrix.repository, source])
  const commit = execFileSync('git', ['-C', source, 'rev-parse', 'HEAD'], { encoding: 'utf8' }).trim()
  if (commit !== lock.motrix.commit) throw new Error(`${lock.motrix.tag} is now ${commit}, not ${lock.motrix.commit}`)
  run('git', ['-C', source, 'apply', ...patches])
  await copyFile(features, path.join(source, 'src/server/android-features.ts'))
  // Texts that speak of a server, those that upstream has not translated, and new ones.
  const changes = JSON.parse(await readFile(texts, 'utf8'))
  for (const name of readdirSync(path.join(source, 'src/shared/locales'))) {
    if (!name.endsWith('.json')) continue
    const file = path.join(source, 'src/shared/locales', name)
    const locale = { ...JSON.parse(await readFile(file, 'utf8')), android: {} }
    // Some names have dots in them, such as "files.selected.read".
    const change = (level, key, text) => {
      if (level === locale.android || typeof level[key] === 'string') return Boolean((level[key] = text))
      return Object.keys(level).some((part) => key.startsWith(`${part}.`) && change(level[part], key.slice(part.length + 1), text))
    }
    for (const [key, text] of Object.entries({ ...changes['en-US'], ...changes[name.slice(0, -5)] })) {
      if (!change(locale, key, text)) throw new Error(`${name} has no text ${key}`)
    }
    await writeFile(file, `${JSON.stringify(locale, null, 2)}\n`)
  }
  const node = { cwd: source, env: { ...process.env, COREPACK_ENABLE_DOWNLOAD_PROMPT: '0' } }
  run('corepack', ['pnpm', 'install', '--frozen-lockfile', '--ignore-scripts', '--reporter=silent'], node)
  run('corepack', ['pnpm', 'exec', 'tsc', '--noEmit'], node)
  for (const config of ['vite.server.config.ts', 'vite.renderer.web.config.ts']) {
    run('corepack', ['pnpm', 'exec', 'vite', 'build', '--logLevel', 'error', '--config', config], node)
  }
  await writeFile(sourceStamp, wantedSource)
}

function findStrip() {
  for (const name of [process.env.LLVM_STRIP, 'llvm-strip', ...[21, 20, 19, 18, 17, 16, 15, 14].map((v) => `llvm-strip-${v}`)]) {
    try {
      if (name) execFileSync(name, ['--version'], { stdio: 'ignore' })
      if (name) return name
    } catch {}
  }
  throw new Error('llvm-strip not found: install the llvm package or set LLVM_STRIP')
}
const strip = findStrip()

// Three things in musl and aria2 that do not go together with Android. `mark` finds
// the spot in the machine code, `bytes` go right after it.
const ANDROID_FIXES = {
  // accept() is refused with SIGSYS. accept4() is not, and the unused arguments
  // that musl passes to accept() are what accept4() wants: no flags.
  accept: {
    'arm64-v8a': { mark: /\x06\0\x80\xd2\x05\0\x80\xd2\x04\0\x80\xd2[^]{4}(?=\x40\x19\x80\xd2)/g, bytes: '401e80d2' }, // mov x0, #242
    x86_64: { mark: /\x6a\0\x45\x31\xc9\x45\x31\xc0[^]{3}\xbf(?=\x2b\0\0\0)/g, bytes: '20010000' }, // mov $288, %edi
  },
  // The engine lists the network addresses once, when it starts, and never asks
  // for the address of a server if there were none: the phone was offline, or
  // Android refused (Android 16 does). Without this check it always asks.
  network: {
    'arm64-v8a': { mark: /(?=\xff\x43\x08\xd1\xfd\x7b\0\xa9[^]{68}\x83\xd1\x80\x52)/g, bytes: 'c0035fd6' }, // ret
    x86_64: { mark: /(?=\x55\x48\x89\xe5\x41\x57\x41\x56\x41\x55\x41\x54\x53\x48\x81\xec\xd8\x01\0\0[^]{29}\x8d\x05[^]{4}\xb9\x8c\x06\0\0)/g, bytes: 'c3' }, // ret
  },
  // A refused call kills the process while SIGSYS is blocked, so shim.c cannot
  // answer it. musl makes one (membarrier, until Android 9) when it loads a library
  // with all signals blocked. Takes SIGSYS out of app_mask and all_mask.
  masks: Object.fromEntries(abis.map((abi) => [abi, { mark: /(?=\xff\xff\xff\x7f\xfc\xff{11})/g, bytes: 'ffffff3ffcffffffffffffbfffffffff' }])),
}
async function fixForAndroid(file, abi, ...names) {
  const data = await readFile(file)
  const text = data.toString('latin1')
  for (const name of names) {
    const { mark, bytes } = ANDROID_FIXES[name][abi]
    const found = [...text.matchAll(mark)]
    if (found.length !== 1) throw new Error(`${file}: ${found.length} places for the ${name} fix`)
    data.write(bytes, found[0].index + found[0][0].length, 'hex')
  }
  await writeFile(file, data)
}

await rm(output, { recursive: true, force: true })
const assets = path.join(output, 'assets')
await mkdir(assets, { recursive: true })
let app
for (const abi of abis) {
  const target = lock.abis[abi]
  if (!target) throw new Error(`unknown abi ${abi}`)
  const root = await unpackImage(abi)
  const libs = path.join(output, 'jniLibs', abi)
  await mkdir(libs, { recursive: true })
  const put = async (from, name, stripped = false) => {
    const to = path.join(libs, name)
    await copyFile(from, to)
    await chmod(to, 0o755)
    if (stripped) run(strip, ['--strip-all', to])
  }
  const library = (name) => path.join(root, 'usr/lib', readdirSync(path.join(root, 'usr/lib')).find((file) => new RegExp(`^${name}\\.so\\.\\d+\\.\\d+`).test(file)))
  await put(path.join(root, 'usr/local/bin/node'), 'libnode.so', true)
  await put(path.join(root, 'lib', target.loader), 'libmusl.so')
  await fixForAndroid(path.join(libs, 'libmusl.so'), abi, 'accept', 'masks')
  await put(library('libstdc\\+\\+'), 'libstdcxx.so')
  await put(library('libz'), 'libzlib.so') // for yt-dlp
  await put(path.join(root, 'usr/lib/libgcc_s.so.1'), 'libgcc.so')
  await put(path.join(root, 'app/bin/aria2c'), 'libaria2c.so')
  await fixForAndroid(path.join(libs, 'libaria2c.so'), abi, 'accept', 'network')
  await put(path.join(root, 'app/node_modules/better-sqlite3/prebuilds', target.sqlite), 'libbettersqlite3.so')

  const compile = (name, input, ...flags) =>
    run('python3', ['-m', 'ziglang', 'cc', '-target', target.triple, '-O2', '-s', '-Wall', '-Wno-deprecated-non-prototype',
      '-Wl,-z,max-page-size=65536', ...flags, '-o', path.join(libs, name), path.join(here, 'src', input)], { stdio: ['ignore', 'inherit', 'pipe'] })
  compile('libshim.so', 'shim.c', '-shared', '-fPIC')
  compile('liblauncher.so', 'launcher.c', '-static')
  const crate = path.join(source, 'packages/finalize-fs')
  const crateOutput = path.join(cache, 'cargo')
  run('cargo', ['build', '--release', '--locked', '--target', target.rust], {
    cwd: crate,
    env: { ...process.env, CARGO_TARGET_DIR: crateOutput, RUSTFLAGS: '-C linker=rust-lld -C link-arg=-zmax-page-size=65536' },
  })
  await put(path.join(crateOutput, target.rust, 'release/motrix-finalize-fs'), 'libfinalizefs.so')
  app ??= path.join(root, 'app')
}

// ── Server, web interface and plugins ───────────────────────────────────────
const staged = path.join(output, 'staged')
await cp(app, staged, { recursive: true, filter: (from) => !/\/app\/(bin|dist\/server|dist\/renderer-web)(\/|$)|\/prebuilds\/|\.md$|\.d\.[cm]?ts$|\.map$/.test(from) || /THIRD_PARTY/.test(from) })
for (const part of ['dist/server', 'dist/renderer-web']) await cp(path.join(source, part), path.join(staged, part), { recursive: true })
await mkdir(path.join(staged, 'node_modules/better-sqlite3/prebuilds'), { recursive: true })
await copyFile(path.join(here, 'src/preload.cjs'), path.join(staged, 'preload.cjs'))
const web = path.join(staged, 'dist/renderer-web')
await copyFile(path.join(here, 'src/bridge.js'), path.join(web, 'android-bridge.js'))
const index = path.join(web, 'index.html')
const html = await readFile(index, 'utf8')
if (!html.includes('<head>')) throw new Error('index.html has no <head>')
await writeFile(index, html.replace('<head>', '<head>\n    <script src="./android-bridge.js"></script>'))

const notices = {}
const flatten = (value, prefix, into) => {
  for (const [key, child] of Object.entries(value)) {
    if (typeof child === 'string') into[`${prefix}${key}`] = child
    else flatten(child, `${prefix}${key}.`, into)
  }
  return into
}
const locales = path.join(source, 'src/shared/locales')
for (const file of readdirSync(locales).filter((name) => name.endsWith('.json'))) {
  const { notification, errors, onboarding, quit, settings } = JSON.parse(await readFile(path.join(locales, file), 'utf8'))
  const { browser, cli } = settings.integration
  delete notification.center
  notices[file.slice(0, -5)] = flatten(
    { notification, errors: errors ?? {}, disclaimer: onboarding.disclaimer, quit, pairing: { browser: browser.pairToast, cli: cli.pairToast } }, '', {})
}
await writeFile(path.join(assets, 'notifications.json'), JSON.stringify(notices))

run('zip', ['-q', '-r', '-X', '-6', path.join(assets, 'runtime.zip'), '.'], { cwd: staged })
const id = createHash('sha256').update(await readFile(path.join(assets, 'runtime.zip'))).digest('hex')
await writeFile(path.join(assets, 'runtime.id'), `${lock.motrix.version}-${id.slice(0, 16)}`)
await rm(staged, { recursive: true })
console.log(`runtime ready: ${abis.join(', ')}`)
