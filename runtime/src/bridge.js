// Runs before the Motrix web interface. Inside the Android app it connects the
// page to the phone. In any other browser (access over the local network) the
// `MotrixAndroid` object is missing and this file does nothing.
;(() => {
  const native = window.MotrixAndroid
  if (!native) return

  // ── Requests that only the phone can answer ──
  const OPEN = 'command:openTaskFile'
  const REVEAL = 'command:revealInFolder'
  const REVEAL_OUTPUT = 'command:revealPluginOperation'
  const json = (body, status = 200) =>
    new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
  const webFetch = window.fetch.bind(window)

  const taskPath = async (taskId) => {
    const response = await webFetch('/rpc/query/query%3AgetTaskDetail', {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      credentials: 'same-origin',
      body: JSON.stringify({ args: [taskId] }),
    })
    const task = response.ok ? await response.json() : null
    return task?.finalPath || task?.diskPath || ''
  }

  let signedIn = false
  window.fetch = async (input, init) => {
    const url = typeof input === 'string' ? input : (input.url ?? String(input))
    const channel = /\/rpc\/command\/([^?]+)$/.exec(url)
    const name = channel && decodeURIComponent(channel[1])
    if (name === OPEN || name === REVEAL) {
      const { args } = JSON.parse(init.body)
      const path = await taskPath(args[0].taskId)
      // The app itself says so when nothing on the phone can open the file.
      const missing = (name === OPEN ? native.openFile(path) : native.openFolder(path)) === 'missing'
      if (name === REVEAL) return json({ targetExists: !missing })
      return missing ? json({ error: 'missing' }, 500) : json({ ok: true })
    }
    const response = await webFetch(input, init)
    if (name === REVEAL_OUTPUT && response.ok) native.openFolder(await response.clone().json())
    if (/\/rpc\/auth\/status$/.test(url) && response.ok) {
      const status = await response.json()
      // A session ends after a week. The app knows the password.
      if (signedIn && !status.authed) native.signIn()
      signedIn = status.authed
      // Shows "Open file" and "Open folder", which the page hides on servers.
      return json({
        ...status,
        canLogout: false,
        nasCapabilities: { settings: false, torrentPicker: false, clientGateway: false, ...status.nasCapabilities, fileActions: true },
      })
    }
    return response
  }

  // ── Links, torrents and navigation that come from the phone ──
  let events = null
  const emit = (channel, ...args) =>
    events.dispatchEvent(new MessageEvent('message', { data: JSON.stringify({ channel, args }) }))
  const WebSocketBase = window.WebSocket
  window.WebSocket = class extends WebSocketBase {
    constructor(url, protocols) {
      super(url, ...(protocols === undefined ? [] : [protocols]))
      if (!/\/rpc\/events$/.test(String(url))) return
      this.addEventListener('open', () => {
        events = this
        setTimeout(() => native.ready(), 600)
      })
      this.addEventListener('close', () => {
        if (events === this) events = null
        native.notReady()
      })
    }
  }

  const receive = {
    navigate: ({ path }) => emit('event:navigateTo', path),
    links: ({ text }) => {
      const magnet = /^magnet:\?/i.test(text) && !/\s/.test(text)
      if (magnet) emit('event:setAddTaskMode', { mode: 'links', magnet: text })
      else emit('event:setAddTaskMode', { mode: 'links', url: text })
    },
    newTorrent: () => emit('event:setAddTaskMode', { mode: 'torrent' }),
    torrent: ({ name, base64 }) => {
      const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))
      const transfer = new DataTransfer()
      transfer.items.add(new File([bytes], name, { type: 'application/x-bittorrent' }))
      window.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer: transfer }))
    },
  }

  window.motrixAndroid = {
    receive: (type, payload) => receive[type]?.(payload),
    /** Returns true when the back gesture was used inside the page. */
    back() {
      const layers = document.querySelectorAll(
        '[role="dialog"]:not([hidden]), [role="alertdialog"]:not([hidden]), [role="menu"], [role="listbox"]'
      )
      // Messages at the top of the screen are dialogs too, but go away by themselves.
      const layer = [...layers].filter((e) => e.getClientRects().length > 0 && !e.closest('[aria-live]')).pop()
      const list = document.querySelector('[data-downloads-grid]')
      const selection = list?.querySelector('[role="columnheader"] [role="checkbox"]:not([aria-checked="false"])')
      if (layer || selection) {
        const focused = document.activeElement
        const target = layer ? (layer.contains(focused) ? focused : layer) : list
        target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', bubbles: true, cancelable: true }))
        return true
      }
      if (location.hash && location.hash !== '#/') {
        if (events) emit('event:navigateTo', '/')
        else location.hash = '#/'
        return true
      }
      return false
    },
  }

  // A WebView always reports the light theme to an app with this target version.
  let dark = native.isDark()
  const themeQueries = new Set()
  const matchMedia = window.matchMedia.bind(window)
  window.matchMedia = (query) => {
    const wanted = /prefers-color-scheme:\s*(dark|light)/.exec(query)?.[1]
    if (!wanted) return matchMedia(query)
    const list = new EventTarget()
    Object.defineProperties(list, {
      media: { value: query },
      matches: { get: () => dark === (wanted === 'dark') },
    })
    list.onchange = null
    list.addListener = (listener) => list.addEventListener('change', listener)
    list.removeListener = (listener) => list.removeEventListener('change', listener)
    themeQueries.add(list)
    return list
  }
  receive.theme = (next) => {
    if (next.dark === dark) return
    dark = next.dark
    for (const list of themeQueries) {
      const event = Object.assign(new Event('change'), { matches: list.matches, media: list.media })
      list.dispatchEvent(event)
      list.onchange?.(event)
    }
  }

  // ── Browser features a WebView does not have ──
  const clipboard = {
    readText: async () => native.readClipboard(),
    writeText: async (text) => native.writeClipboard(String(text)),
  }
  Object.defineProperty(Navigator.prototype, 'clipboard', { configurable: true, get: () => clipboard })
  window.open = (url) => {
    if (url) native.openExternal(new URL(url, location.href).href)
    return null
  }
  const saveBlob = async (link) => {
    const blob = await (await webFetch(link.href)).blob()
    const reader = new FileReader()
    reader.onload = () => native.saveFile(link.download || 'motrix', String(reader.result).split(',')[1] ?? '')
    reader.readAsDataURL(blob)
  }
  const click = HTMLAnchorElement.prototype.click
  HTMLAnchorElement.prototype.click = function () {
    if (this.hasAttribute('download') && /^(blob|data):/.test(this.href)) void saveBlob(this)
    else click.call(this)
  }

  // ── Phone settings card and system bar colours ──
  const addPhoneCard = () => {
    const grid = document.querySelector('[data-slot="settings-grid"]')
    const last = grid?.lastElementChild
    if (!last || grid.querySelector('[data-android-card]')) return
    const card = last.cloneNode(true)
    card.dataset.androidCard = ''
    const texts = JSON.parse(native.phoneCard())
    const walker = document.createTreeWalker(card, NodeFilter.SHOW_TEXT)
    const nodes = []
    while (walker.nextNode()) if (walker.currentNode.data.trim()) nodes.push(walker.currentNode)
    if (nodes[0]) nodes[0].data = texts.title
    if (nodes[1]) nodes[1].data = texts.description
    const icon = card.querySelector('img')
    if (icon) {
      icon.removeAttribute('srcset')
      icon.src = `data:image/svg+xml,${encodeURIComponent(
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 52 52"><defs><linearGradient id="a" x2="0" y2="1"><stop stop-color="#8be6a8"/><stop offset="1" stop-color="#2fa866"/></linearGradient></defs><rect x="13" y="4" width="26" height="44" rx="6" fill="url(#a)"/><rect x="16.5" y="9" width="19" height="31" rx="2.5" fill="#fff" fill-opacity=".75"/><circle cx="26" cy="44" r="2" fill="#fff"/></svg>'
      )}`
    }
    card.addEventListener('click', (event) => {
      event.preventDefault()
      event.stopPropagation()
      native.openPhoneSettings()
    }, true)
    grid.append(card)
  }
  // The page is a translucent gradient over the colour of the body. The status
  // bar continues its first colour, the navigation bar its last.
  const canvas = document.createElement('canvas').getContext('2d', { willReadFrequently: true })
  const blend = (...colors) => {
    for (const color of colors) {
      canvas.fillStyle = 'transparent'
      canvas.fillStyle = color
      canvas.fillRect(0, 0, 1, 1)
    }
    const [r, g, b] = canvas.getImageData(0, 0, 1, 1).data
    return (r << 16) | (g << 8) | b
  }
  let bars = ''
  const reportBars = () => {
    const wrapper = document.querySelector('[data-slot="sidebar-wrapper"]')
    if (!wrapper) return
    const { backgroundColor, backgroundImage } = getComputedStyle(wrapper)
    const layers = [getComputedStyle(document.body).backgroundColor, backgroundColor]
    const stops = backgroundImage.match(/(?:rgba?|hsla?|oklab|oklch|color)\([^()]*\)/g) ?? []
    const next = [
      blend(...layers, stops[0] ?? 'transparent'),
      blend(...layers, stops.at(-1) ?? 'transparent'),
      document.documentElement.classList.contains('dark'),
    ]
    if (String(next) === bars) return
    bars = String(next)
    native.setBars(...next)
  }
  let scheduled = false
  const refresh = () => {
    if (scheduled) return
    scheduled = true
    setTimeout(() => {
      scheduled = false
      addPhoneCard()
      reportBars()
    }, 150)
  }
  document.addEventListener('DOMContentLoaded', () => {
    new MutationObserver(refresh).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'style'] })
    refresh()
  })
})()
