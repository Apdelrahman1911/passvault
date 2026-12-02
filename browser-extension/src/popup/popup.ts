import browser from 'webextension-polyfill'
import { password, passphrase } from '../core/generator.ts'
import { SessionStore, type Candidate } from '../core/sessionStore.ts'
const labels = {
    connect: ['Connect to desktop', 'الاتصال بتطبيق سطح المكتب'],
    approve: ['All six words match the desktop', 'الكلمات الست مطابقة لتطبيق سطح المكتب'],
    lock: ['Lock', 'قفل'],
    locked: ['Locked', 'مقفل'],
    connecting: ['Waiting for desktop', 'بانتظار سطح المكتب'],
    compare: ['Compare these words on both devices', 'قارن الكلمات على الجهازين'],
    waiting: ['Waiting for desktop approval', 'بانتظار موافقة سطح المكتب'],
    ready: ['Unlocked', 'مفتوح'],
    refresh: ['Refresh', 'تحديث'],
    favorites: ['Favorites', 'المفضلة'],
    search: ['Search logins', 'بحث في الحسابات'],
    fill: ['Fill login', 'تعبئة بيانات الدخول'],
    copy: ['Copy password', 'نسخ كلمة المرور'],
    otp: ['Show code', 'عرض الرمز'],
    fillOtp: ['Fill code', 'تعبئة الرمز'],
    generator: ['Generator', 'المولّد'],
    password: ['Password', 'كلمة مرور'],
    phrase: ['Passphrase', 'عبارة مرور'],
    settings: ['Settings', 'الإعدادات'],
    theme: ['Theme', 'المظهر'],
    system: ['System', 'النظام'],
    dark: ['Dark', 'داكن'],
    light: ['Light', 'فاتح'],
    trigger: ['Show inline button', 'عرض زر التعبئة'],
    error: ['Request unavailable or denied', 'الطلب غير متاح أو مرفوض'],
    vault: ['Vault', 'الخزنة'],
}
const el = (id: string) => document.getElementById(id)!
const input = (id: string) => el(id) as HTMLInputElement
let ar = navigator.language.startsWith('ar')
const t = (key: string) => (labels as Record<string, string[]>)[key]?.[Number(ar)] ?? key
let words = '',
    phase = '',
    items: Candidate[] = [],
    selected: Candidate | undefined,
    context: any
let code = '',
    expires = 0,
    epoch = 0
const store = new SessionStore(() => {})
function translate() {
    document.documentElement.dir = ar ? 'rtl' : 'ltr'
    document.documentElement.lang = ar ? 'ar' : 'en'
    el('lang').textContent = ar ? 'English' : 'العربية'
    for (const node of document.querySelectorAll<HTMLElement>('[data-label],button[id]:not(#lang)'))
        node.textContent = t(node.dataset.label ?? node.id)
    input('search').placeholder = t('search')
    el('switch').setAttribute('aria-label', t('vault'))
    el('status').textContent = t(phase)
}
function clear() {
    epoch++
    items = []
    selected = undefined
    context = undefined
    code = ''
    words = ''
    for (const id of ['items', 'title', 'user', 'code', 'words', 'generated', 'switch', 'origin'])
        el(id).replaceChildren()
    input('search').value = ''
    el('detail').hidden = true
    el('vault').hidden = true
}
const send = (type: string, extra = {}) => browser.runtime.sendMessage({ type, ...extra }) as Promise<any>
function render() {
    el('items').replaceChildren(
        ...store.search(items, input('search').value).map((item) => {
            const button = document.createElement('button')
            button.textContent = item.title
            button.onclick = () => {
                selected = item
                code = ''
                el('detail').hidden = false
                el('title').textContent = item.title
                el('user').textContent = item.username
            }
            return button
        }),
    )
}
async function list() {
    const current = ++epoch
    selected = undefined
    code = ''
    el('detail').hidden = true
    items = []
    render()
    const result = await send('list', { vault: input('switch').value })
    if (current !== epoch) return
    context = result.context
    el('origin').textContent = context.origin
    items = result.items
    el('switch').replaceChildren(
        ...result.vaults.map(
            (v: { id: string; name: string }) => new Option(v.name, v.id, false, v.id === result.vault),
        ),
    )
    render()
}
async function state() {
    const result = await send('state')
    if (phase === result.phase && words === (result.words ?? '')) return
    phase = result.phase
    words = result.words ?? ''
    if (phase === 'locked') clear()
    el('words').textContent = words
    el('status').textContent = t(phase)
    el('approve').hidden = phase !== 'compare'
    el('connect').hidden = phase !== 'locked'
    el('vault').hidden = phase !== 'ready'
    el('lock').hidden = phase === 'locked'
    if (phase === 'ready') await list()
}
function error() {
    el('status').textContent = t('error')
}
function click(id: string, fn: () => unknown) {
    el(id).onclick = () => Promise.resolve().then(fn).catch(error)
}
async function release(action: string, fields: string[]) {
    if (!selected) return
    const current = epoch
    const value = await send('release', {
        action,
        fields,
        handle: selected.handle,
        context,
        vault: input('switch').value,
    })
    if (current !== epoch || phase !== 'ready') return
    if (action === 'copy') await navigator.clipboard.writeText(value.password)
    const otp = action === 'display' ? { code: value.totp, expires: value.expiresAt } : undefined
    await list()
    if (otp && phase === 'ready') {
        code = otp.code
        expires = otp.expires
        el('detail').hidden = false
        tick()
    }
}
function tick() {
    const seconds = Math.ceil((expires - Date.now()) / 1000)
    el('code').textContent = code && seconds > 0 ? code + ' · ' + seconds + ' s' : ''
}
click('lang', async () => {
    ar = !ar
    translate()
    await browser.storage.local.set({ lang: ar ? 'ar' : 'en' })
})
click('connect', async () => {
    await send('connect')
    await state()
})
click('approve', async () => {
    await send('approve', { words })
    await state()
})
click('lock', async () => {
    await send('lock')
    await state()
})
click('fill', () =>
    release(
        'fill',
        ['username', 'password'].filter((f) => context.fields.includes(f)),
    ),
)
click('fillOtp', () => release('fill', ['totp']))
click('copy', () => release('copy', ['password']))
click('otp', () => release('display', ['totp']))
click('password', () => {
    el('generated').textContent = password()
})
click('phrase', () => {
    el('generated').textContent = passphrase()
})
input('fav').onchange = () => {
    store.favoritesOnly = input('fav').checked
    render()
}
input('inline').onchange = () => browser.storage.local.set({ inline: input('inline').checked })
input('theme').onchange = () => {
    document.documentElement.dataset.theme = input('theme').value
    void browser.storage.local.set({ theme: input('theme').value })
}
input('search').oninput = render
input('switch').onchange = () => list().catch(error)
const port = browser.runtime.connect({ name: 'popup' })
function locked() {
    clear()
    phase = ''
    void state().catch(error)
}
port.onMessage.addListener(locked)
port.onDisconnect.addListener(locked)
void browser.storage.local
    .get(['lang', 'inline', 'theme'])
    .then((p) => {
        if (p.lang) ar = p.lang === 'ar'
        input('inline').checked = p.inline !== false
        document.documentElement.dataset.theme = input('theme').value = String(p.theme ?? 'auto')
        translate()
        return state()
    })
    .catch(error)
click('refresh', list)
setInterval(() => {
    tick()
    void state().catch(error)
}, 500)
