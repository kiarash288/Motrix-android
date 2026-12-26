// Opens the web interface in a phone-sized Chromium with a stand-in for the
// `MotrixAndroid` object of MainActivity.kt, and checks bridge.js.
// Started by e2e.mjs with UI=1. usage: node ui.mjs <origin> <token> <download url>
import { createRequire } from 'node:module'
import fs from 'node:fs'

const { chromium } = createRequire(import.meta.url)('playwright')
const [origin, token, download] = process.argv.slice(2)
const shots = process.env.SHOTS
const check = (name, ok, detail = '') => {
  console.log(`${ok ? 'ok  ' : 'FAIL'} ui: ${name} ${detail}`)
  if (!ok) process.exitCode = 1
}
const browser = await chromium.launch()
const context = await browser.newContext({
  viewport: { width: 392, height: 800 }, isMobile: true, hasTouch: true, deviceScaleFactor: 2, locale: 'fa-IR', colorScheme: 'light',
})
await context.addInitScript(() => {
  const calls = (window.calls = [])
  const record = (name, answer) => (...args) => (calls.push([name, ...args]), answer)
  window.MotrixAndroid = {
    ready: record('ready'), signIn: record('signIn'), notReady: record('notReady'), isDark: () => false,
    openFile: record('openFile', 'ok'), openFolder: record('openFolder', 'ok'), openExternal: record('openExternal'),
    readClipboard: () => 'https://clip.test/a.zip', writeClipboard: record('writeClipboard'), saveFile: record('saveFile'),
    phoneCard: () => JSON.stringify({ title: 'تنظیمات گوشی', description: 'پس‌زمینه، شروع خودکار' }),
    openPhoneSettings: record('openPhoneSettings'), setBars: record('setBars'),
  }
})
const page = await context.newPage()
page.setDefaultTimeout(10_000)
const problems = []
page.on('pageerror', (e) => problems.push(e.message))
page.on('console', (m) => m.type() === 'error' && problems.push(m.text()))
const shot = async (name) => { if (shots) { fs.mkdirSync(shots, { recursive: true }); await page.waitForTimeout(500); await page.screenshot({ path: `${shots}/${name}.png` }) } }
const calls = (name) => page.evaluate((n) => window.calls.filter((c) => c[0] === n), name)
const send = (type, payload) => page.evaluate(([t, p]) => window.motrixAndroid.receive(t, p), [type, payload])
const back = () => page.evaluate(() => window.motrixAndroid.back())
const step = async (name, run) => {
  try {
    check(name, true, (await run()) ?? '')
  } catch (error) {
    check(name, false, error.message.split('\n').slice(0, 4).join(' | '))
    await shot(`failed-${name.replaceAll(' ', '-')}`)
  }
}
const expect = (ok, detail) => { if (!ok) throw new Error(detail) }
const dialog = page.locator('[role=dialog]:visible')

const signIn = await context.request.post(`${origin}/rpc/auth/login`, { headers: { origin }, data: { token } })
expect(signIn.ok(), 'sign-in failed')
await step('starts and reports ready', async () => {
  await page.goto(`${origin}/`)
  await page.waitForFunction(() => window.calls.some((c) => c[0] === 'ready'))
  await page.waitForFunction(() => window.calls.some((c) => c[0] === 'setBars'))
  await shot('dashboard')
  return (await calls('setBars')).at(-1).slice(1, 3).map((c) => `#${c.toString(16).padStart(6, '0')}`).join(' ')
})
await step('shared link fills the new download form', async () => {
  await send('links', { text: download })
  await dialog.waitFor()
  await page.waitForFunction((u) => [...document.querySelectorAll('textarea,input')].some((e) => e.value.includes(u)), download)
  await shot('new-download')
})
await step('back closes the form first', async () => {
  expect(await back(), 'not handled')
  await dialog.waitFor({ state: 'hidden' })
})
await step('several links and a magnet link', async () => {
  await send('links', { text: `${download}\n${download}?2` })
  await page.waitForFunction((u) => [...document.querySelectorAll('textarea,input')].some((e) => e.value.includes(`${u}\n${u}?2`)), download)
  await back()
  await dialog.waitFor({ state: 'hidden' })
  await send('links', { text: `magnet:?xt=urn:btih:${'a'.repeat(40)}` })
  await page.waitForFunction(() => [...document.querySelectorAll('textarea,input')].some((e) => e.value.startsWith('magnet:?')))
  await back()
  await dialog.waitFor({ state: 'hidden' })
})
await step('torrent file opens the torrent form', async () => {
  const torrent = `d8:announce18:http://t.test/annc4:infod6:lengthi5e4:name9:hello.txt12:piece lengthi16384e6:pieces20:${'x'.repeat(20)}ee`
  await send('torrent', { name: 'hello.torrent', base64: Buffer.from(torrent).toString('base64') })
  await dialog.waitFor()
  await page.getByText('hello.txt').first().waitFor()
  await shot('torrent')
  // Motrix asks before it throws away a chosen torrent.
  await back()
  await page.getByRole('button', { name: 'کنار گذاشتن' }).click()
  await dialog.first().waitFor({ state: 'hidden' })
})
await step('notification opens a page', async () => {
  await send('navigate', { path: '/downloads/completed' })
  await page.waitForURL(/#\/downloads\/completed/)
  await page.getByText('sample.bin').first().waitFor()
  await shot('completed')
})
await step('open file reaches the phone', async () => {
  const id = await page.evaluate(async () => {
    const r = await fetch('/rpc/query/query%3AlistTasks', { method: 'POST', headers: { 'content-type': 'application/json' }, body: '{"args":[]}' })
    return (await r.json()).find((t) => t.status === 'completed').id
  })
  await send('navigate', { path: `/downloads/all?task=${id}` })
  await page.getByRole('button', { name: /باز کردن فایل/ }).first().click()
  await page.waitForFunction(() => window.calls.some((c) => c[0] === 'openFile'))
  await shot('details')
  return (await calls('openFile'))[0][1].split('/').pop()
})
await step('list for a phone, with details after a touch', async () => {
  await send('navigate', { path: '/downloads/all' })
  const details = page.locator('.downloads-inspector-popup')
  for (let i = 0; i < 2 && (await details.count()); i++) { await back(); await details.waitFor({ state: 'detached' }) }
  const row = page.locator('[data-task-id]').first()
  const list = page.locator('[data-testid="virtual-list-container"]')
  expect(await list.evaluate((e) => e.scrollWidth <= e.clientWidth), 'the list is wider than the phone')
  await row.tap()
  await details.waitFor()
  await back()
  await details.waitFor({ state: 'detached' })
  expect((await page.locator('[data-task-id][aria-selected=true]').count()) === 0, 'the download stays selected')
  // The back key also takes back a selection.
  await row.getByRole('checkbox').tap()
  await back()
  expect((await page.locator('[data-task-id][aria-selected=true]').count()) === 0 && /downloads/.test(page.url()), page.url())
})
await step('back returns to the dashboard, then leaves', async () => {
  for (let i = 0; i < 4 && !/#\/$/.test(page.url()); i++) { await back(); await page.waitForTimeout(400) }
  expect(/#\/$/.test(page.url()), page.url())
  expect((await back()) === false, 'back was used on the dashboard')
})
await step('phone card in settings', async () => {
  await send('navigate', { path: '/settings' })
  await page.locator('[data-android-card]').waitFor()
  await page.locator('[data-android-card]').scrollIntoViewIfNeeded()
  await shot('settings')
  await page.locator('[data-android-card]').click()
  expect((await calls('openPhoneSettings')).length === 1 && /settings/.test(page.url()), page.url())
})
await step('settings that upstream only has on computers', async () => {
  await send('navigate', { path: '/settings/integration' })
  await page.getByRole('button', { name: /yt-dlp/ }).first().waitFor()
  const open = async (card) => {
    await back()
    await dialog.waitFor({ state: 'hidden' })
    await send('navigate', { path: `/settings/${card}` })
    await dialog.waitFor()
  }
  await open('network')
  await page.getByRole('switch', { name: 'فعال کردن نگاشت درگاه' }).waitFor()
  await open('general')
  await page.getByRole('switch', { name: 'تأیید پیش از خروج' }).waitFor()
  await page.getByRole('combobox').filter({ hasText: 'هر دو' }).first().waitFor()
  if (shots) {
    await page.setViewportSize({ width: 392, height: 2600 })
    for (const card of ['general', 'appearance', 'downloads', 'bittorrent', 'integration', 'network', 'advanced', 'about']) {
      await open(card)
      await shot(`settings-${card}`)
    }
    await page.setViewportSize({ width: 392, height: 800 })
  }
  await back()
  await dialog.waitFor({ state: 'hidden' })
})
await step('close after downloads, in the menu of the list', async () => {
  await send('navigate', { path: '/downloads/all' })
  const more = page.locator('[data-slot="downloads-more"]')
  await more.click()
  const item = page.getByRole('menuitemcheckbox').or(page.getByRole('menuitem')).filter({ hasText: 'Motrix' }).first()
  await item.waitFor()
  await shot('downloads-more')
  await item.click()
  await page.locator('[data-slot="downloads-more"][data-active="true"]').waitFor()
  await more.click()
  await item.click()
  await page.locator('[data-slot="downloads-more"][data-active="false"]').waitFor()
})
await step('create a torrent file', async () => {
  await page.locator('[data-slot="motrix-menu-trigger"]').tap()
  await page.getByRole('menuitem', { name: 'فایل' }).tap()
  await page.getByRole('menuitem', { name: /ساخت فایل تورنت/ }).tap()
  await dialog.getByRole('button', { name: 'انتخاب فایل' }).tap()
  await page.getByRole('option').filter({ hasText: 'sample.bin' }).first().tap()
  await dialog.last().getByRole('button', { name: 'انتخاب فایل' }).tap()
  await page.getByRole('option').first().waitFor({ state: 'hidden' })
  await dialog.getByRole('button', { name: 'ساخت', exact: true }).tap()
  await dialog.getByRole('button', { name: /ذخیره/ }).tap()
  await page.waitForFunction(() => window.calls.some((c) => c[0] === 'saveFile'))
  await shot('create-torrent')
  const [, name, base64] = (await calls('saveFile')).at(-1)
  expect(name === 'sample.bin.torrent' && /4:name10:sample\.bin/.test(Buffer.from(base64, 'base64').toString('latin1')), name)
  await back()
  await dialog.waitFor({ state: 'hidden' })
})
await step('arrange the dashboard, and back leaves it as it was', async () => {
  await send('navigate', { path: '/' })
  const order = () => page.evaluate(() => [...document.querySelectorAll('[data-dashboard-tile-id]')].map((e) => e.dataset.dashboardTileId).join(' '))
  await page.getByRole('button', { name: 'پیکربندی' }).tap()
  const before = await order()
  await page.getByRole('button', { name: 'پایین بردن کاشی' }).first().tap()
  await page.waitForFunction((b) => [...document.querySelectorAll('[data-dashboard-tile-id]')].map((e) => e.dataset.dashboardTileId).join(' ') !== b, before)
  await shot('dashboard-edit')
  expect(await back(), 'not handled')
  await page.getByRole('button', { name: 'پیکربندی' }).waitFor()
  expect((await order()) === before, `${before} became ${await order()}`)
})
await step('every page fits a narrow phone and has its texts', async () => {
  const cards = ['general', 'appearance', 'downloads', 'bittorrent', 'integration', 'network', 'advanced', 'about']
  const wrong = []
  await page.setViewportSize({ width: 360, height: 2000 })
  for (const path of ['/', '/downloads/all', '/trackers', '/plugins', '/notifications', '/plugins/diagnostics', '/settings', ...cards.map((card) => `/settings/${card}`)]) {
    if (await dialog.count()) { await back(); await dialog.first().waitFor({ state: 'hidden' }) }
    await send('navigate', { path })
    if (cards.some((card) => path.endsWith(card))) await dialog.waitFor()
    await page.waitForTimeout(600)
    wrong.push(...(await page.evaluate((path) => {
      const inside = (e) => { const r = e.getBoundingClientRect(); return r.left >= -1 && r.right <= innerWidth + 1 }
      return [...document.querySelectorAll('body *')].flatMap((e) => {
        const own = [...e.childNodes].filter((n) => n.nodeType === Node.TEXT_NODE).map((n) => n.data.trim())
        const found = [e.ariaLabel, e.title, e.placeholder, ...own].filter((s) => /^[a-z][a-zA-Z]+(\.[a-zA-Z_]+){2,}$/.test(s ?? '') && !/motrix/.test(s)).map((s) => `${path}: no text for ${s}`)
        if (e.closest('[aria-hidden=true], .sr-only, [inert]') || !e.checkVisibility() || inside(e)) return found
        // Something else cuts it off or lets it scroll.
        for (let p = e.parentElement; p; p = p.parentElement) if (getComputedStyle(p).overflowX !== 'visible' && inside(p)) return found
        return [...found, `${path}: ${e.tagName} "${(e.innerText ?? '').slice(0, 30)}" is outside the screen`]
      })
    }, path)))
  }
  await back()
  await page.setViewportSize({ width: 392, height: 800 })
  expect(!wrong.length, wrong.slice(0, 5).join(' | '))
})
await step('on its side, the title stands clear of the buttons', async () => {
  await page.setViewportSize({ width: 760, height: 360 })
  await send('navigate', { path: '/downloads/all' })
  await page.waitForTimeout(600)
  const room = await page.evaluate(() => {
    const visible = (selector) => [...document.querySelectorAll(selector)].filter((e) => e.checkVisibility()).map((e) => e.getBoundingClientRect())
    const [title] = visible('[data-slot="panel-shell-header"] > :first-child')
    return Math.min(...visible('[data-slot="window-chrome-actions"] button').map(({ left }) => left)) - title.right
  })
  await shot('landscape')
  await page.setViewportSize({ width: 392, height: 800 })
  expect(room >= 8, `${room} px`)
  return `${room} px`
})
await step('follows the dark theme of the phone', async () => {
  await send('theme', { dark: true })
  await page.waitForFunction(() => document.documentElement.classList.contains('dark'))
  await page.waitForFunction(() => window.calls.filter((c) => c[0] === 'setBars').at(-1)?.[3] === true)
  await send('navigate', { path: '/' })
  await shot('dashboard-dark')
})
await step('clipboard and external links', async () => {
  expect((await page.evaluate(() => navigator.clipboard.readText())) === 'https://clip.test/a.zip', 'read')
  await page.evaluate(() => { window.open('https://motrix.app/') })
  expect((await calls('openExternal')).length === 1, 'external')
})
await step('no way to sign out, and a new sign-in after a week', async () => {
  await page.locator('[data-slot="motrix-menu-trigger"]').click()
  await page.getByRole('menuitem').first().waitFor()
  await shot('menu')
  const items = await page.getByRole('menuitem').allInnerTexts()
  await back()
  await context.clearCookies()
  await page.evaluate(() => window.dispatchEvent(new Event('focus')))
  await page.waitForFunction(() => window.calls.some((c) => c[0] === 'signIn'))
  expect(!items.some((text) => /خروج/.test(text)), items.join(', '))
  return items.join(', ')
})
// The plugin list comes from the internet, which a test machine may not have.
const real = problems.filter((p) => !/registry|Failed to load resource|dl\.motrix\.app/i.test(p))
check('no script errors', real.length === 0, real.slice(0, 5).join(' | ').slice(0, 600))
await browser.close()
