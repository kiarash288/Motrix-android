// Installs the debug build on an emulator (or a spare phone) and uses it the way a person does.
//   node app/test/device.mjs <debug apk> [screenshot folder]
// Needs Node.js 22, adb, one connected device without Motrix, and internet access.
import { execFileSync } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'

const [apk, shots] = process.argv.slice(2)
const APP = 'app.motrix.android'
const FOLDER = '/sdcard/Download/Motrix'
// Android 16 can take more than 90 seconds to install the app when it has just started.
const adb = (...args) => execFileSync('adb', args, { encoding: 'utf8', maxBuffer: 1 << 28, timeout: args[0] === 'install' ? 300_000 : 90_000 })
const shell = (command) => adb('shell', command).trim()
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const until = async (what, fn, ms = 60_000) => {
  let problem = ''
  for (const end = Date.now() + ms; Date.now() < end; await sleep(500)) {
    try {
      const value = await fn()
      if (value) return value
    } catch (error) {
      problem = ` (${error.message.split('\n')[0]})`
    }
  }
  throw new Error(`timed out: ${what}${problem}`)
}
const expect = (ok, detail) => { if (!ok) throw new Error(detail) }

// ── Screen ──────────────────────────────────────────────────────────────────
const unescape = (text) => text.replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(n)).replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&')
/** Everything on the screen that Android can describe, except the page itself. */
const screen = () =>
  [...shell('F=/data/local/tmp/screen.xml; rm -f $F; uiautomator dump $F > /dev/null 2>&1; cat $F 2> /dev/null || true').matchAll(/<node ([^>]*)>/g)].map(([, node]) =>
    Object.fromEntries([...node.matchAll(/([\w-]+)="([^"]*)"/g)].map(([, key, value]) => [key, unescape(value)])))
const words = (nodes) => nodes.filter((node) => node.text).map((node) => node.text).join(' | ')
const middle = ({ bounds }) => {
  const [left, top, right, bottom] = bounds.match(/\d+/g).map(Number)
  return { x: (left + right) >> 1, y: (top + bottom) >> 1 }
}
const tap = (node) => shell(`input tap ${middle(node).x} ${middle(node).y}`)
const button = (id) => (node) => node['resource-id'].endsWith(`/${id}`) && node.enabled === 'true'
const shot = (name) => {
  if (!shots) return
  fs.mkdirSync(shots, { recursive: true })
  fs.writeFileSync(path.join(shots, `${name}.png`), execFileSync('adb', ['exec-out', 'screencap', '-p'], { maxBuffer: 1 << 28, timeout: 30_000 }))
}
let failed = 0
const TAGS = ['Motrix:V', 'MotrixDns:V', 'AndroidRuntime:E', 'chromium:W', 'ActivityManager:W', 'TileLifecycleManager:V', 'TileServices:V', 'audit:W', '*:S']
const step = async (name, run) => {
  const started = Date.now()
  const clock = shell("date '+%m-%d %H:%M:%S.000'")
  try {
    const detail = await run()
    console.log(`ok   ${name} ${detail ?? ''} [${((Date.now() - started) / 1000).toFixed(1)} s]`)
    return true
  } catch (error) {
    failed++
    console.log(`FAIL ${name}: ${error.message}`)
    try {
      shot(`failed-${name.replace(/\W+/g, '-')}`)
      console.log(`     on the screen: ${words(screen())}`)
      if (shots) adb('pull', '/data/local/tmp/screen.xml', path.join(shots, `failed-${name.replace(/\W+/g, '-')}.xml`))
    } catch {}
    try { console.log(adb('logcat', '-d', '-T', clock, ...TAGS).split('\n').slice(-150).join('\n')) } catch {}
    try { console.log(adb('exec-out', 'run-as', APP, 'tail', '-n', '40', 'files/server.log')) } catch {}
    return false
  }
}

// ── The page inside the app, over the debugging port of the WebView ─────────
class Page {
  static async open() {
    const port = adb('forward', 'tcp:0', `localabstract:webview_devtools_remote_${shell(`pidof ${APP}`)}`).trim()
    const list = await (await fetch(`http://127.0.0.1:${port}/json`)).json()
    const page = new Page()
    page.socket = new WebSocket(list.find((target) => target.type === 'page').webSocketDebuggerUrl)
    page.waiting = new Map()
    page.socket.onmessage = ({ data }) => {
      const { id, result, error } = JSON.parse(data)
      const { resolve, reject } = page.waiting.get(id) ?? {}
      if (error) reject?.(new Error(error.message))
      else resolve?.(result)
      page.waiting.delete(id)
    }
    await new Promise((resolve, reject) => { page.socket.onopen = resolve; page.socket.onerror = () => reject(new Error('no connection to the page')) })
    return page
  }
  id = 0
  send(method, params) {
    return new Promise((resolve, reject) => {
      this.waiting.set(++this.id, { resolve, reject })
      this.socket.send(JSON.stringify({ id: this.id, method, params }))
      setTimeout(() => reject(new Error(`the page did not answer: ${method}`)), 30_000).unref()
    })
  }
  async run(fn, ...args) {
    const expression = `(${fn})(...${JSON.stringify(args)})`
    const { result, exceptionDetails } = await this.send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true })
    if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text)
    return result.value
  }
  until(what, fn, ...args) {
    return until(what, () => this.run(fn, ...args), 30_000)
  }
}

// ── Files for the phone to download from this computer ──────────────────────
const body = randomBytes(6 * 1024 * 1024)
const sha256 = (data) => createHash('sha256').update(data).digest('hex')
const clips = path.join(import.meta.dirname, '../../runtime/test/clip')
const TYPES = { '.html': 'text/html', '.mpd': 'application/dash+xml', '.mp4': 'video/mp4', '.m4a': 'audio/mp4' }
const server = http.createServer(async (req, res) => {
  const slow = req.url.includes('slow')
  const clip = /^\/clip\/([\w.]+)$/.exec(req.url)?.[1]
  const content = clip ? fs.readFileSync(path.join(clips, clip)) : body
  const ranges = !req.url.includes('slow.bin')
  const range = ranges && /bytes=(\d+)-(\d*)/.exec(req.headers.range ?? '')
  const from = range ? Number(range[1]) : 0
  const part = content.subarray(from, range?.[2] ? Number(range[2]) + 1 : undefined)
  res.writeHead(range ? 206 : 200, {
    'content-type': TYPES[path.extname(clip ?? '')] ?? 'application/octet-stream', 'content-length': part.length, ...(ranges && { 'accept-ranges': 'bytes' }),
    ...(range && { 'content-range': `bytes ${from}-${from + part.length - 1}/${content.length}` }),
  })
  if (req.method === 'HEAD') return res.end()
  if (!slow) return res.end(part)
  // About 15 seconds, or a quarter of an hour in which the notification rarely changes.
  for (let i = 0; i < part.length && !res.destroyed; i += 1 << 17) {
    res.write(part.subarray(i, i + (1 << 17)))
    await sleep(req.url.includes('slower') ? 20_000 : 300)
  }
  res.end()
})
await new Promise((r) => server.listen(0, '127.0.0.1', r))
const web = `http://127.0.0.1:${server.address().port}`
adb('reverse', `tcp:${server.address().port}`, `tcp:${server.address().port}`)

// ── Steps ───────────────────────────────────────────────────────────────────
const sdk = Number(shell('getprop ro.build.version.sdk'))
const webView = /Current WebView package.*?\((?:[\w.]+), ([\d.]+)\)/.exec(shell('dumpsys webviewupdate'))?.[1] ?? '?'
const modern = Number.parseInt(webView) >= 111
console.log(`Android ${shell('getprop ro.build.version.release')} (API ${sdk}), WebView ${webView}, ${shell('getprop ro.product.cpu.abi')}, SELinux ${shell('getenforce')}`)
if (shell(`pm list packages ${APP}`)) throw new Error('Motrix is already installed on this device. Remove it first.')
// Without this, Android explains how to leave a full screen app on top of whatever comes next.
shell('settings put secure immersive_mode_confirmations confirmed')

let page
let token
const rpc = async (kind, name, ...args) => {
  const response = await fetch(`http://127.0.0.1:${rpc.port}/rpc/${kind}/${encodeURIComponent(`${kind}:${name}`)}`, {
    method: 'POST', headers: { 'content-type': 'application/json', authorization: `Bearer ${token}` }, body: JSON.stringify({ args }),
  })
  const text = await response.text()
  expect(response.ok, `${name}: ${response.status} ${text}`)
  return text ? JSON.parse(text) : null
}
// The way the home screen does it. Android 13 and later then ask whether an app may show notifications.
const launch = () => shell(`am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n ${APP}/.MainActivity`)
const share = (text) => shell(`am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '${text}' -n ${APP}/.MainActivity`)
const finished = (name, ms) => until(`${name} is downloaded`, async () => {
  const task = (await rpc('query', 'listTasks')).find((t) => JSON.stringify(t).includes(name))
  expect(task?.status !== 'error', `${task?.errorCode} ${task?.errorMessage}`)
  return task?.status === 'completed' && task
}, ms)
const engineReady = async () => (await (await fetch(`http://127.0.0.1:${rpc.port}/healthz`)).json()).engine?.state === 'ready'
const openPage = async () => {
  const next = await Page.open()
  const drawn = await next.run(() => Boolean(window.MotrixAndroid && document.querySelector('[data-slot="sidebar-wrapper"]')))
  return drawn && !screen().some((node) => node['resource-id'].endsWith('/status')) && next
}
const resumed = () => /ResumedActivity[^\n]*? ([\w.]+)\/[\w.$]+/.exec(shell('dumpsys activity activities | grep ResumedActivity'))?.[1]
const programs = () => shell('ps -A -o ARGS').split('\n').filter((line) => /libnode\.so|libaria2c\.so/.test(line)).length
/** What the app and its programs keep in memory for themselves. */
const memory = () => {
  const uid = /uid:(\d+)/.exec(shell(`pm list packages -U ${APP}`))[1]
  return shell("su 0 sh -c 'cat /proc/[0-9]*/status' 2> /dev/null | grep -E '^(Name|Uid|RssAnon|VmSwap):'").split('Name:')
    .filter((process) => process.match(/Uid:\s+(\d+)/)?.[1] === uid)
    .map((process) => {
      const sizes = [...process.matchAll(/(?:RssAnon|VmSwap):\s+(\d+)/g)].map(([, size]) => Number(size))
      return `${process.trim().split('\n')[0]} ${Math.round(sizes.reduce((sum, size) => sum + size, 0) / 1024)} MB`
    }).join(', ')
}
const openPhoneSettings = () => shell(`su 0 am start -n ${APP}/.PhoneSettingsActivity`)
/** Changes a switch of the phone settings. The list forgets a tap that comes before it has shown the change of the last one. */
const flip = async (title) => {
  const row = () => {
    const nodes = screen()
    const at = nodes.findIndex((node) => title.test(node.text))
    return at >= 0 && { ...nodes[at], on: nodes.slice(at).find((node) => node.checkable === 'true').checked }
  }
  const before = await until(`the switch ${title.source}`, row)
  tap(before)
  await until(`the change of ${title.source}`, () => ![undefined, before.on].includes(row().on))
}
const field = (text) => [...document.querySelectorAll('textarea, input')].some((e) => e.value.includes(text))
const formClosed = () => !document.querySelector('[data-slot="add-task-form-footer"]')
const back = () => shell('input keyevent KEYCODE_BACK')
/** Opens the notifications and finds a button. Without a text to look for, in the one that stays while Motrix runs. */
const notificationButton = (label, near = /^(No active downloads|دانلود فعالی نیست|↓ .*|دریافت .*)$/) =>
  until(`the button ${label}`, async () => {
    // Again each time, because a swipe can also close them.
    shell('cmd statusbar expand-notifications')
    await sleep(1_500)
    const nodes = screen()
    const found = nodes.find((node) => label.test(node.text))
    if (found) return found
    // The arrow is above the text or beside it, depending on the version. Below other notifications, the text may be out of sight.
    const text = nodes.find((node) => near.test(node.text))
    const distance = (arrow) => Math.abs(middle(arrow).y - middle(text).y)
    const [arrow] = text ? nodes.filter(button('expand_button')).sort((a, b) => distance(a) - distance(b)) : []
    if (arrow && arrow['content-desc'] !== 'Collapse') tap(arrow)
    else if (nodes.length) shell('input swipe 500 1500 500 900 300')
    await sleep(1_500)
  }, 90_000)

await step('install', () => {
  const answer = adb('install', apk).trim().split('\n').pop()
  if (sdk >= 33) shell(`cmd locale set-app-locales ${APP} --locales fa-IR`)
  return answer
})
const running = await step('first start', async () => {
  launch()
  const seen = new Set()
  await until('the page', async () => {
    const nodes = screen()
    // The notice, an old WebView, and what Android itself asks on this version.
    const next = nodes.find(button('aerr_wait')) ?? nodes.find(button('permission_allow_all_button')) ?? nodes.find(button('permission_allow_button')) ??
      nodes.find(button('continue_button')) ?? (nodes.some((node) => /web view|نمایشگر وب/.test(node.text)) ? nodes.find(button('button2')) : nodes.find(button('button1')))
    if (next) {
      const text = words(nodes).slice(0, 300)
      if (!seen.has(text)) shot(`start-${seen.size + 1}`), console.log(`     asked: ${text}`)
      seen.add(text)
      tap(next)
      return false
    }
    const store = adb('exec-out', 'run-as', APP, 'cat', `shared_prefs/${APP}_preferences.xml`)
    token = /name="token">([^<]+)</.exec(store)?.[1]
    rpc.port ??= token && adb('forward', 'tcp:0', 'tcp:18700').trim()
    return (await engineReady()) && (!modern || (page = await openPage()))
  }, 180_000)
  shot('dashboard')
  if (page && sdk >= 33) expect(await page.run(() => document.documentElement.lang === 'fa'), 'the page is not in the language of the app')
  const filter = /Seccomp:\s*(\d)/.exec(shell(`cat /proc/$(pidof ${APP})/status`))?.[1]
  return `${filter === '0' ? 'without' : 'with'} the system call filter, ${page ? await page.run(() => `${document.documentElement.lang} ${innerWidth}x${innerHeight}`) : 'no page'}`
})
if (!running) process.exit(1)

await step('downloads go to the shared Download folder', async () => {
  if (page) {
    share(`Look at this: ${web}/sample.bin`)
    await page.until('the form', field, `${web}/sample.bin`)
    shot('new-download')
    await page.run(() => [...document.querySelectorAll('[data-slot="add-task-form-footer"] button')].pop().click())
  } else {
    await rpc('command', 'createTask', { type: 'http', uris: [`${web}/sample.bin`], saveDir: '/storage/emulated/0/Download/Motrix' })
  }
  const task = await finished('sample.bin')
  expect(shell(`sha256sum ${FOLDER}/sample.bin`).startsWith(sha256(body)), 'the file is damaged')
  return task.finalPath
})
await step('notification of a finished download', async () => {
  const title = await until('notification', () => /android\.title=[^\n]*sample\.bin[^\n]*/.exec(shell(`dumpsys notification --noredact`))?.[0])
  shell('cmd statusbar expand-notifications')
  await sleep(2_000)
  shot('notification')
  shell('cmd statusbar collapse')
  return title
})
await step('a secure download by name', async () => {
  const url = 'https://raw.githubusercontent.com/agalwood/Motrix/v2.7.2/package.json'
  await rpc('command', 'createTask', { type: 'http', uris: [url], saveDir: '/storage/emulated/0/Download/Motrix' })
  await finished('package.json')
  expect(JSON.parse(shell(`cat ${FOLDER}/package.json`)).version === '2.7.2', 'wrong file')
})
if (page) {
  await step('magnet link from another app, and the back key', async () => {
    const magnet = `magnet:?xt=urn:btih:${'a'.repeat(40)}`
    shell(`am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d '${magnet}'`)
    await page.until('the form', field, magnet)
    back()
    await page.until('the form closes', formClosed)
  })
  await step('torrent file from another app', async () => {
    const torrent = `d8:announce18:http://t.test/annc4:infod6:lengthi5e4:name9:hello.txt12:piece lengthi16384e6:pieces20:${'x'.repeat(20)}ee`
    const file = path.join(os.tmpdir(), 'hello.torrent')
    fs.writeFileSync(file, torrent)
    adb('push', file, '/sdcard/Download/hello.torrent')
    shell(`am start -W -a android.intent.action.VIEW -t application/x-bittorrent -d file:///sdcard/Download/hello.torrent -n ${APP}/.MainActivity`)
    await page.until('the file list', () => [...document.querySelectorAll('[role=dialog]')].some((e) => e.innerText.includes('hello.txt')))
    shot('torrent')
    back()
    await page.until('the question', () => Boolean(document.querySelector('[data-slot="dialog-footer"]')))
    await page.run(() => document.querySelector('[data-slot="dialog-footer"]').lastElementChild.click())
    await page.until('the form closes', formClosed)
  })
  await step('motrix:// link', async () => {
    shell(`am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d motrix://plugins`)
    await page.until('the plugins', () => location.hash.startsWith('#/plugins'))
    await sleep(1_500)
    shot('plugins')
  })
  await step('dark theme of the phone', async () => {
    await page.run(() => window.motrixAndroid.receive('navigate', { path: '/downloads/all' }))
    shell('cmd uimode night yes')
    await page.until('the dark theme', () => document.documentElement.classList.contains('dark'))
    await sleep(1_000)
    shot('downloads-dark')
    shell('cmd uimode night no')
    await page.until('the light theme', () => !document.documentElement.classList.contains('dark'))
    shot('downloads')
  })
  await step('a touch opens the details of a download, a long one its menu', async () => {
    const { taskId } = await rpc('command', 'createTask', { type: 'http', uris: [`${web}/slower.bin`], connections: 1, saveDir: '/storage/emulated/0/Download/Motrix' })
    await page.until('the download', (id) => Boolean(document.querySelector(`[data-task-id="${id}"]`)), taskId)
    await sleep(1_500)
    const [x, y] = await page.run((id) => {
      const { left, top, width, height } = document.querySelector(`[data-task-id="${id}"]`).getBoundingClientRect()
      return [left + width / 2, top + height / 2].map((at) => at * devicePixelRatio)
    }, taskId)
    const [left, top] = screen().find((node) => node.class === 'android.webkit.WebView').bounds.match(/\d+/g).map(Number)
    const place = `${Math.round(left + x)} ${Math.round(top + y)}`
    shell(`input tap ${place}`)
    await page.until('the details', () => document.querySelector('.downloads-inspector-popup')?.innerText.includes('slower.bin'))
    await sleep(1_000)
    shot('details')
    back()
    await page.until('the list', () => !document.querySelector('.downloads-inspector-popup, [data-task-id][aria-selected="true"]'))
    shell(`input swipe ${place} ${place} 1200`)
    await page.until('the menu', () => document.querySelector('[role="menu"]')?.innerText.includes('حذف'))
    await sleep(500)
    shot('menu')
    back()
    await page.until('the menu closes', () => !document.querySelector('[role="menu"]'))
    expect(await page.run(() => location.hash.startsWith('#/downloads')), 'the back key left the list')
    await rpc('command', 'removeTask', { taskId, deleteWithFiles: true })
  })
  await step('turning the phone keeps the page', async () => {
    await page.run(() => { window.sameLoad = true })
    const turn = async (side) => {
      shell(`settings put system user_rotation ${side}`)
      await page.until('the new shape', (wide) => window.sameLoad && innerWidth > innerHeight === wide, side === 1)
    }
    shell('settings put system accelerometer_rotation 0')
    await turn(1)
    await sleep(1_500)
    shot('landscape')
    await turn(0)
  })
  await step('font size of the phone', async () => {
    const width = () => page.run(() => {
      const text = document.body.appendChild(document.createElement('span'))
      text.textContent = 'Motrix'.repeat(10)
      text.style.cssText = 'position: absolute; font-size: 40px'
      const { width } = text.getBoundingClientRect()
      text.remove()
      return width
    })
    const normal = await width()
    // Android starts the screen again for this, and the page with it.
    const change = (scale, percent) => {
      shell(`settings put system font_scale ${scale}`)
      return until(`text at ${percent} %`, async () => {
        page = (await openPage()) || page
        return Math.abs((await width()) / normal * 100 - percent) < 3
      })
    }
    await change('1.5', 115)
    await page.run(() => window.motrixAndroid.receive('navigate', { path: '/downloads/all' }))
    await sleep(1_500)
    shot('large-text')
    await change('1.0', 100)
  })
  if (sdk >= 31) await step('colour of the wallpaper', async () => {
    await rpc('command', 'updateSettings', { app: { sidebarColor: 'auto' } })
    await page.until('the colour', () => Boolean(document.documentElement.style.getPropertyValue('--sidebar-hue')))
    shot('colour')
    await rpc('command', 'updateSettings', { app: { sidebarColor: 'cyan' } })
    return page.run(() => document.documentElement.style.getPropertyValue('--system-accent-color'))
  })
}
await step('phone settings', async () => {
  if (page) {
    await page.run(() => window.motrixAndroid.receive('navigate', { path: '/settings' }))
    await page.until('the card', () => Boolean(document.querySelector('[data-android-card]')))
    shot('settings')
    await page.run(() => document.querySelector('[data-android-card]').click())
  } else openPhoneSettings()
  const lan = /other devices|دستگاه‌های دیگر/
  await until('the screen', () => screen().find((node) => lan.test(node.text)))
  shot('phone-settings')
  await flip(lan)
  // Ports 18700 (490C) and 16801 (41A1) open to the network after the restart.
  const sockets = () => shell('cat /proc/net/tcp /proc/net/tcp6')
  await until('access from other devices', () => /\b0+:490C .* 0A /.test(sockets()) && /\b0+:41A1 .* 0A /.test(sockets()))
  shot('phone-settings-lan')
  const address = await until('the address', () => /http:\/\/[\d.]+:18700/.exec(screen().map((node) => node.text).join('\n'))?.[0])
  await flip(/^(Start when the phone starts|اجرا هنگام روشن شدن گوشی)$/)
  await flip(lan)
  await until('no access', () => /0100007F:490C .* 0A /.test(sockets()) && !/\b0+:(490C|41A1) .* 0A /.test(sockets()))
  back()
  if (page) page = await until('the page', openPage)
  else await until('the engine', engineReady)
  return address
})
await step('downloads continue in the background', async () => {
  await rpc('command', 'createTask', { type: 'http', uris: [`${web}/slow.bin`], saveDir: '/storage/emulated/0/Download/Motrix' })
  shell('input keyevent KEYCODE_HOME')
  await until('wake lock', () => /motrix:downloads/.test(shell('dumpsys power')), 10_000)
  shell('cmd statusbar expand-notifications')
  await sleep(2_500)
  shot('speed')
  shell('cmd statusbar collapse')
  await finished('slow.bin')
  await until('the phone may sleep again', () => !/PARTIAL_WAKE_LOCK\s+'motrix:downloads'/.test(shell('dumpsys power')), 10_000)
})
await step('buttons of the notification', async () => {
  const { taskId } = await rpc('command', 'createTask', { type: 'http', uris: [`${web}/slower.bin`], connections: 1, saveDir: '/storage/emulated/0/Download/Motrix' })
  const becomes = (status) => until(status, async () => (await rpc('query', 'getTaskDetail', taskId)).status === status, 20_000)
  await becomes('downloading')
  tap(await notificationButton(/^(Pause all|توقف همه)$/i))
  await becomes('paused')
  tap(await notificationButton(/^(Resume all|ادامهٔ همه)$/i))
  await becomes('downloading')
  // Asks first, because a download is running.
  tap(await notificationButton(/^(quit|خروج)$/i))
  const stay = await until('the question', () => screen().find((node) => /^(cancel|لغو)$/i.test(node.text)))
  shot('quit-question')
  tap(stay)
  await notificationButton(/^(Pause all|توقف همه)$/i)
  shell('cmd statusbar collapse')
  expect(programs() >= 2, 'Motrix stopped')
  await rpc('command', 'removeTask', { taskId, deleteWithFiles: true })
})
await step('opens a finished file and its folder in other apps', async () => {
  const other = async (name) => {
    const app = await until('the other app', () => resumed() !== APP && resumed())
    await sleep(1_500)
    shot(name)
    launch()
    await until('Motrix', () => resumed() === APP)
    return app
  }
  launch()
  await rpc('command', 'createTask', { type: 'http', uris: [`${web}/clip/video.mp4`], saveDir: '/storage/emulated/0/Download/Motrix' })
  const { id } = await finished('video.mp4')
  tap(await notificationButton(/^(open file|باز کردن فایل)$/i, /video\.mp4/))
  const apps = [await other('open-file')]
  if (page) {
    page = await until('the page', openPage)
    // What the button "Open folder" in the page does.
    const answer = await page.run(async (taskId) => (await fetch('/rpc/command/command%3ArevealInFolder', {
      method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ args: [{ taskId }] }),
    })).text(), id)
    expect(JSON.parse(answer).targetExists, answer)
    apps.push(await other('open-folder'))
    page = await until('the page', openPage)
  }
  return apps.join(', ')
})
await step('tracker lists and a plugin from the store', async () => {
  const { totalFetched } = await rpc('command', 'syncTrackers')
  expect(totalFetched > 0, 'no trackers')
  const known = new Set((await rpc('query', 'listPlugins')).map((plugin) => plugin.id ?? plugin.manifest?.id))
  const store = await until('the store', async () => {
    const plugins = await rpc('query', 'listRegistryPlugins')
    expect(plugins.length, JSON.stringify(await rpc('query', 'getRegistryStatus')))
    return plugins
  })
  const wanted = store.find((plugin) => plugin.compatible && !known.has(plugin.id))
  expect(wanted, `nothing to install among ${store.length} plugins`)
  const staged = await rpc('command', 'installPlugin', { sourceType: 'registry', pluginId: wanted.id })
  expect(staged.committed || staged.stagingId, JSON.stringify(staged))
  if (!staged.committed) await rpc('command', 'confirmPluginInstall', { stagingId: staged.stagingId, grants: {} })
  expect(JSON.stringify(await rpc('query', 'listPlugins')).includes(wanted.id), 'the plugin is not in the list')
  await rpc('command', 'uninstallPlugin', { pluginId: wanted.id })
  return `${totalFetched} trackers, ${store.length} plugins, ${wanted.id}`
})
await step('yt-dlp and FFmpeg install and save a video with its sound', async () => {
  for (const command of ['installYtdlp', 'installFfmpeg']) {
    const result = await rpc('command', command)
    expect(result.ok ?? result.phase === 'installed', `${command}: ${JSON.stringify(result)}`)
  }
  const { version } = await rpc('query', 'getYtdlpDetection')
  const { active } = await rpc('query', 'getFfmpegDetection')
  expect(version && active?.version, 'a tool does not run')
  await rpc('command', 'updateSettings', { media: { ytdlpEnabled: true } })
  const { taskId } = await rpc('command', 'createTask', { type: 'http', uris: [`${web}/clip/watch.html`], parseAsVideo: true, saveDir: '/storage/emulated/0/Download/Motrix' })
  const { finalPath } = await until('the video', async () => {
    const task = await rpc('query', 'getTaskDetail', taskId)
    expect(task.status === 'completed', JSON.stringify(task).slice(0, 1500))
    return task
  })
  const video = execFileSync('adb', ['exec-out', `cat '${finalPath}'`])
  expect(video.toString('latin1').split('trak').length === 3, 'the video or its sound is missing')
  return `${version}, ${active.version}, ${path.basename(finalPath)}`
})
if (sdk >= 30) await step('memory', memory)
await step('downloads wait for the network that the user wants', async () => {
  const { taskId } = await rpc('command', 'createTask', { type: 'http', uris: [`${web}/slower.bin`], connections: 1, saveDir: '/storage/emulated/0/Download/Motrix' })
  const becomes = (status) => until(status, async () => (await rpc('query', 'getTaskDetail', taskId)).status === status, 90_000)
  const says = (title) => until(title.source, () => title.test(shell('dumpsys notification --noredact')), 30_000)
  const wifiOnly = async () => {
    openPhoneSettings()
    await flip(/^(Only on Wi-Fi|فقط با وای‌فای)$/)
    back()
  }
  await becomes('downloading')
  await wifiOnly()
  try {
    shell('su 0 svc wifi disable')
    await becomes('paused')
    await says(/android\.title=.*(Waiting for Wi-Fi|منتظر وای‌فای)/)
    expect(!/PARTIAL_WAKE_LOCK\s+'motrix:downloads'/.test(shell('dumpsys power')), 'the phone stays awake')
    shell('cmd statusbar expand-notifications')
    await sleep(2_000)
    shot('waiting')
    shell('cmd statusbar collapse')
    shell('su 0 svc data disable')
    await says(/android\.title=.*(Waiting for internet|منتظر اینترنت)/)
  } finally {
    shell('su 0 svc data enable')
    shell('su 0 svc wifi enable')
  }
  if (sdk >= 30) shell('su 0 cmd wifi connect-network AndroidWifi open || true')
  await becomes('downloading')
  await wifiOnly()
  await rpc('command', 'removeTask', { taskId, deleteWithFiles: true })
})
await step('quit from the notification', async () => {
  expect(programs() >= 2, `only ${programs()} programs were running`)
  const quit = await notificationButton(/^(quit|خروج)$/i)
  shot('quit')
  tap(quit)
  await until('all programs end', () => programs() === 0, 20_000)
  shell('cmd statusbar collapse')
})
await step('starts and stops with the quick settings tile', async () => {
  const tile = `${APP}/.MotrixTile`
  shell(`cmd statusbar add-tile ${tile}`)
  // The notifications of Motrix are below the tiles.
  const tapTile = async () => tap(await until('the tile', async () => {
    const [found] = screen().filter((node) => node.package === 'com.android.systemui' && /^Motrix(,|$)/.test(node.text || node['content-desc']))
      .sort((a, b) => middle(a).y - middle(b).y)
    if (found) return found
    // Android forgets this while it is busy.
    shell('cmd statusbar expand-settings')
    await sleep(1_500)
  }))
  await tapTile()
  await until('all programs start', () => programs() >= 2, 30_000)
  await until('the engine', engineReady)
  shot('tile')
  await tapTile()
  await until('all programs end', () => programs() === 0, 20_000)
  shell('cmd statusbar collapse')
  shell(`cmd statusbar remove-tile ${tile}`)
})
await step('starts with the phone', async () => {
  shell(`su 0 am broadcast -a android.intent.action.BOOT_COMPLETED -p ${APP}`)
  await until('all programs start', () => programs() >= 2, 30_000)
})
await step('closes itself in the background, and comes back', async () => {
  const open = async () => {
    launch()
    await until('the engine', engineReady)
    if (modern) page = await until('the page', openPage)
  }
  await open()
  shell('input keyevent KEYCODE_HOME')
  await until('all programs end', () => programs() === 0, 90_000)
  await open()
  shot('back')
  return `${(await rpc('query', 'listTasks')).length} downloads in the list`
})

const slowNames = adb('logcat', '-d', '-v', 'time', '-s', 'MotrixDns:V').split('\n').filter((line) => line.includes('MotrixDns'))
if (slowNames.length) console.log(`     names: ${slowNames.length} slow answers\n${slowNames.slice(0, 20).join('\n')}`)
const crashes = adb('logcat', '-d', '-b', 'crash').split('\n').filter((line) => line.includes(APP))
await step('no crashes', () => expect(crashes.length === 0, crashes.join('\n')))
server.close()
process.exit(failed ? 1 : 0)
