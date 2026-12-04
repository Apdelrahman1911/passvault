import browser from 'webextension-polyfill'
import { password, passphrase } from '../core/generator.ts'
import type { CopySecretResult, DocumentContext } from '../core/nativeProtocol.ts'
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
    previous: ['Previous results', 'النتائج السابقة'],
    next: ['Next results', 'النتائج التالية'],
    noResults: ['No matching logins', 'لا توجد حسابات مطابقة'],
    copyUnavailable: [
        'Password copy requires a compatible desktop app',
        'يتطلب نسخ كلمة المرور تطبيق سطح مكتب متوافقًا',
    ],
    copied: ['Password copied', 'تم نسخ كلمة المرور'],
    filled: ['Filled', 'تمت التعبئة'],
    codeShown: ['Code displayed', 'تم عرض الرمز'],
    selectionGone: [
        'The selected login is no longer in these results',
        'الحساب المحدد لم يعد ضمن هذه النتائج',
    ],
    otpSeconds: ['s', 'ث'],
    passkeys: ['Passkeys for this site', 'مفاتيح المرور لهذا الموقع'],
    noPasskeys: ['No passkeys for this site', 'لا توجد مفاتيح مرور لهذا الموقع'],
}
const el = (id: string) => document.getElementById(id)!
const input = (id: string) => el(id) as HTMLInputElement
const button = (id: string) => el(id) as HTMLButtonElement
const vault = el('switch') as HTMLSelectElement
const theme = el('theme') as HTMLSelectElement
const emptyCapabilities = { copySecret: false, passkeys: false, candidatePaging: false }
interface CandidatePage {
    context: DocumentContext
    vault: string
    vaults: { id: string; name: string }[]
    items: Candidate[]
    nextCursor: string | null
    capabilities: typeof emptyCapabilities
}

let ar = navigator.language.startsWith('ar')
const t = (key: string) => (labels as Record<string, string[]>)[key]?.[Number(ar)] ?? key
let words = ''
let phase = ''
let status = ''
let items: Candidate[] = []
let selected: Candidate | undefined
let context: DocumentContext | undefined
let capabilities = emptyCapabilities
let page: (string | null)[] = [null]
let nextCursor: string | null = null
let queryTimer: ReturnType<typeof setTimeout>
let code = ''
let expires = 0
let epoch = 0
let busy = false
const store = new SessionStore(() => {})

function announce(message: string) {
    status = message
    el('status').textContent = t(message)
}

function translate() {
    document.documentElement.dir = ar ? 'rtl' : 'ltr'
    document.documentElement.lang = ar ? 'ar' : 'en'
    el('lang').textContent = ar ? 'English' : 'العربية'
    el('lang').lang = ar ? 'en' : 'ar'
    for (const node of document.querySelectorAll<HTMLElement>('[data-label],button[id]:not(#lang)'))
        node.textContent = t(node.dataset.label ?? node.id)
    input('search').placeholder = t('search')
    vault.setAttribute('aria-label', t('vault'))
    announce(status)
    render()
    tick()
}

function clearCode() {
    code = ''
    tick()
}

function closeDetail(restoreFocus = false) {
    selected = undefined
    clearCode()
    el('title').textContent = el('user').textContent = ''
    el('detail').hidden = true
    if (restoreFocus) {
        const result = el('items').querySelector('button')
        const target = result ?? input('search')
        target.focus()
    }
}

function clear() {
    epoch++
    clearTimeout(queryTimer)
    items = []
    context = undefined
    capabilities = emptyCapabilities
    page = [null]
    nextCursor = null
    busy = false
    words = ''
    closeDetail()
    for (const id of ['items', 'words', 'generated', 'switch', 'origin', 'passkeyItems'])
        el(id).replaceChildren()
    input('search').value = ''
    el('vault').hidden = true
}

function sameSite(a: DocumentContext | undefined, b: DocumentContext) {
    return (
        a?.tabId === b.tabId &&
        a.origin === b.origin &&
        a.documentToken === b.documentToken &&
        a.documentId === b.documentId
    )
}

const send = (type: string, extra = {}) => browser.runtime.sendMessage({ type, ...extra }) as Promise<any>
function detail(item: Candidate) {
    selected = item
    el('detail').hidden = false
    el('title').textContent = item.title
    el('user').textContent = item.username
    updateActions()
}

function updateActions() {
    button('copy').disabled = busy || !capabilities.copySecret
    el('copyUnavailable').hidden = capabilities.copySecret
    button('fill').disabled = busy || !context?.fields.some((f) => f === 'username' || f === 'password')
    button('fillOtp').disabled = busy || !context?.fields.includes('totp')
    button('otp').disabled = busy
    button('previous').disabled = busy || page.length === 1
    button('next').disabled = busy || !nextCursor
    button('passkeys').hidden = !capabilities.passkeys
    button('passkeys').disabled = busy
}

function render() {
    const results = capabilities.candidatePaging ? items : store.search(items, input('search').value)
    el('items').replaceChildren(
        ...results.map((item) => {
            const control = document.createElement('button')
            control.dir = 'auto'
            control.textContent = item.title
            control.onclick = () => {
                clearCode()
                detail(item)
            }
            return control
        }),
    )
    el('noResults').hidden = !context || results.length !== 0
    updateActions()
}

async function list(pages: (string | null)[] = [null], preserve = false) {
    clearTimeout(queryTimer)
    const current = ++epoch
    const oldContext = context
    const requestedVault = vault.value
    if (!preserve) {
        closeDetail()
        items = []
        nextCursor = null
        render()
    }
    el('passkeyItems').replaceChildren()
    let result: CandidatePage
    try {
        result = await send('list', {
            vault: requestedVault,
            searchQuery: input('search').value.trim(),
            cursor: pages.at(-1),
            limit: 20,
            favoritesOnly: store.favoritesOnly,
        })
    } catch (err) {
        if (current !== epoch) return false
        throw err
    }
    if (current !== epoch) return false
    context = result.context
    capabilities = result.capabilities
    el('origin').textContent = context.origin
    items = result.items
    page = pages
    nextCursor = result.nextCursor
    vault.replaceChildren(...result.vaults.map((v) => new Option(v.name, v.id, false, v.id === result.vault)))
    render()
    if (preserve && selected) {
        const selectionId = selected.selectionId
        const match =
            selectionId &&
            sameSite(oldContext, result.context) &&
            requestedVault === result.vault &&
            items.find((item) => item.selectionId === selectionId)
        if (match) detail(match)
        else closeDetail(true)
    }
    return true
}

async function state() {
    const result = await send('state')
    if (phase === result.phase && words === (result.words ?? '')) return
    phase = result.phase
    words = result.words ?? ''
    if (phase === 'locked') clear()
    el('words').textContent = words
    announce(phase)
    el('approve').hidden = phase !== 'compare'
    el('connect').hidden = phase !== 'locked'
    el('vault').hidden = phase !== 'ready'
    el('lock').hidden = phase === 'locked'
    if (phase === 'ready') await list()
}

function error() {
    announce('error')
}

function click(id: string, fn: () => unknown) {
    el(id).onclick = () => Promise.resolve().then(fn).catch(error)
}

async function release(action: string, fields: string[]) {
    if (!selected || !context || busy) return
    const current = epoch
    const selection = selected
    let message = 'error'
    busy = true
    announce('')
    updateActions()
    try {
        const value = await send('release', {
            action,
            fields,
            handle: selection.handle,
            context,
            vault: vault.value,
        })
        if (current !== epoch || phase !== 'ready') return
        if (action === 'copy') {
            const copied: CopySecretResult = value
            if (copied.copied !== true) throw Error('Copy failed')
            message = 'copied'
        } else if (action === 'fill') {
            message = 'filled'
        } else if (action === 'display') {
            if (selected === selection) {
                code = value.totp
                expires = value.expiresAt
                tick()
            }
            message = 'codeShown'
        }
    } catch {
        if (current !== epoch || phase !== 'ready') return
    } finally {
        if (current !== epoch) {
            busy = false
            updateActions()
        }
    }
    try {
        if (!(await list(page, true))) return
        const displayed = selected?.selectionId === selection.selectionId && !!code
        announce(message === 'codeShown' && !displayed ? 'selectionGone' : message)
    } catch {
        closeDetail(true)
        error()
    } finally {
        busy = false
        updateActions()
    }
}

function tick() {
    const seconds = Math.ceil((expires - Date.now()) / 1000)
    if (seconds <= 0) code = ''
    el('otpValue').textContent = code
    el('otpTime').textContent = code ? ` · ${seconds} ${t('otpSeconds')}` : ''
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
        ['username', 'password'].filter((f) => context?.fields.includes(f)),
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
click('previous', () => list(page.slice(0, -1)))
click('next', () => list([...page, nextCursor]))
click('passkeys', async () => {
    const current = epoch
    const result = await send('passkey.list', { context })
    if (current !== epoch) return
    el('passkeyItems').replaceChildren(
        ...result.map(({ name }: { name: string }) => {
            const item = document.createElement('li')
            item.dir = 'auto'
            item.textContent = name
            return item
        }),
    )
    announce(result.length ? 'passkeys' : 'noPasskeys')
})
function queryChanged() {
    epoch++
    closeDetail()
    clearTimeout(queryTimer)
    if (capabilities.candidatePaging) {
        items = []
        nextCursor = null
        queryTimer = setTimeout(() => void list().catch(error), 250)
    }
    render()
}
input('fav').onchange = () => {
    store.favoritesOnly = input('fav').checked
    queryChanged()
}
input('inline').onchange = () => browser.storage.local.set({ inline: input('inline').checked })
theme.onchange = () => {
    document.documentElement.dataset.theme = theme.value
    void browser.storage.local.set({ theme: theme.value })
}
input('search').oninput = queryChanged
vault.onchange = () => void list().catch(error)
const port = browser.runtime.connect({ name: 'popup' })
function locked() {
    clear()
    phase = ''
    void state().catch(error)
}
port.onMessage.addListener((message) => {
    if ((message as { type?: string })?.type === 'context-changed' && phase !== 'ready') return
    locked()
})
port.onDisconnect.addListener(locked)
void browser.storage.local
    .get(['lang', 'inline', 'theme'])
    .then((p) => {
        if (p.lang) ar = p.lang === 'ar'
        input('inline').checked = p.inline !== false
        document.documentElement.dataset.theme = theme.value = String(p.theme ?? 'auto')
        translate()
        return state()
    })
    .catch(error)
click('refresh', () => list())
setInterval(() => {
    tick()
    void state().catch(error)
}, 500)
