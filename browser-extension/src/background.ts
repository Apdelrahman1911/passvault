import browser from 'webextension-polyfill'
import { NativeProtocol, HOST, fitsNativeEnvelope, unbase64, base64 } from './core/nativeProtocol.ts'
import { loadIdentity } from './core/identity.ts'
import { canonicalOrigin } from './core/originMatcher.ts'
import { SessionStore } from './core/sessionStore.ts'
declare const FAMILY: string
type Port = browser.Runtime.Port
let port: Port | undefined
let channel: NativeProtocol | undefined
let phase: 'locked' | 'connecting' | 'compare' | 'waiting' | 'ready' = 'locked'
let pendingSeed: Uint8Array | undefined
let approved = false
let pin: string | undefined
let timeout: ReturnType<typeof setTimeout> | undefined
let generation = 0
const choices = new Map<
    string,
    { handle: string; vault: string; documentToken: string; tabId: number; expires: number }
>()
let selectionTab: number | undefined
let navigation = 0
function invalidateSelection() {
    navigation++
    choices.clear()
    if (requests.size) store.lock()
}
browser.webNavigation.onCommitted.addListener((frame) => {
    if (frame.frameId === 0 && frame.tabId === selectionTab) invalidateSelection()
})
browser.webNavigation.onHistoryStateUpdated.addListener((frame) => {
    if (frame.frameId === 0 && frame.tabId === selectionTab) invalidateSelection()
})
browser.tabs.onActivated.addListener(invalidateSelection)
const requests = new Map<string, { ok: (v: any) => void; fail: () => void }>()
const popupPorts = new Set<Port>()
const store = new SessionStore(() => {
    generation++
    choices.clear()
    phase = 'locked'
    clearTimeout(timeout)
    channel?.lock()
    channel = undefined
    pendingSeed?.fill(0)
    pendingSeed = undefined
    approved = false
    const previous = port
    port = undefined
    previous?.disconnect()
    for (const p of requests.values()) p.fail()
    requests.clear()
    for (const p of popupPorts) p.postMessage({ type: 'locked' })
    void browser.tabs
        .query({})
        .then((tabs) =>
            Promise.allSettled(
                tabs.filter((t) => t.id).map((t) => browser.tabs.sendMessage(t.id!, { type: 'clear' })),
            ),
        )
})
browser.runtime.onConnect.addListener((p) => {
    if (p.name !== 'popup' || p.sender?.url !== browser.runtime.getURL('popup/index.html')) return
    popupPorts.add(p)
    p.onDisconnect.addListener(() => popupPorts.delete(p))
})
function post(type: string, data: unknown) {
    if (!channel) throw Error('Disconnected')
    const epoch = generation
    if (FAMILY === 'safari') {
        void browser.runtime
            .sendNativeMessage(HOST, { type, data })
            .then(async (reply) => {
                if (epoch === generation && reply) await receive(reply)
            })
            .catch(() => {
                if (epoch === generation) store.lock()
            })
    } else {
        if (!port) throw Error('Disconnected')
        port.postMessage({ type, data })
    }
}
async function ready() {
    if (!pendingSeed || !approved || !channel) return
    const epoch = generation
    channel.acceptApproval(pendingSeed)
    pendingSeed.fill(0)
    pendingSeed = undefined
    if (!pin) await browser.storage.local.set({ peerPin: channel.peer })
    if (epoch !== generation) return
    clearTimeout(timeout)
    phase = 'ready'
    store.touch()
    await browser.alarms.create('lock-check', { periodInMinutes: 1 })
}
function approve() {
    if (!channel || phase !== 'compare') throw Error('No comparison pending')
    phase = 'waiting'
    approved = true
    post('approval', base64(channel.approve()))
    return ready()
}
async function receive(msg: any) {
    if (
        !msg ||
        typeof msg !== 'object' ||
        Array.isArray(msg) ||
        Object.keys(msg).length !== 2 ||
        !fitsNativeEnvelope(msg)
    )
        throw Error('Invalid native envelope')
    if (!channel) throw Error('Locked')
    if (msg.type === 'noise' && phase === 'connecting') {
        channel.handshake(unbase64(msg.data))
        post('noise', base64(channel.handshake()!))
        phase = 'compare'
        if (pin) await approve()
    } else if (msg.type === 'approval' && ['compare', 'waiting'].includes(phase) && !pendingSeed) {
        pendingSeed = unbase64(msg.data)
        await ready()
    } else if (msg.type === 'frame' && phase === 'ready') {
        if (Date.now() >= store.deadline) {
            store.lock()
            return
        }
        const result = channel.open(msg.data)
        if (result.verb === 'locked') {
            store.lock()
            return
        }
        if (result.verb !== 'reply' || !requests.has(result.id)) throw Error('Invalid response')
        const waiter = requests.get(result.id)!
        requests.delete(result.id)
        if (result.ok === true) waiter.ok(result.value)
        else waiter.fail()
    } else throw Error('Unexpected native message')
}
async function connect() {
    if (phase !== 'locked') return
    phase = 'connecting'
    const epoch = generation
    try {
        const saved = await browser.storage.local.get(['peerPin', 'pairAttempts'])
        if (saved.peerPin !== undefined && typeof saved.peerPin !== 'string') throw Error('Invalid pin')
        pin = saved.peerPin
        // Reserve attempts before starting so restarting the background cannot bypass the limit.
        if (!pin) {
            const attempts: number[] = (Array.isArray(saved.pairAttempts) ? saved.pairAttempts : []).filter(
                (t: number) => t > Date.now() - 600000,
            )
            if (attempts.length >= 3) throw Error('Pairing limit reached')
            await browser.storage.local.set({ pairAttempts: [...attempts, Date.now()] })
        }
        const identity = await loadIdentity()
        if (epoch !== generation) {
            identity.privateKey.fill(0)
            return
        }
        channel = new NativeProtocol(true, identity, FAMILY, browser.runtime.id, pin)
        if (FAMILY !== 'safari') {
            const current = browser.runtime.connectNative(HOST)
            port = current
            let queue = Promise.resolve()
            current.onMessage.addListener((msg) => {
                queue = queue
                    .then(async () => {
                        if (current === port) await receive(msg)
                    })
                    .catch(() => {
                        if (current === port) store.lock()
                    })
            })
            current.onDisconnect.addListener(() => {
                if (current === port) store.lock()
            })
        }
        timeout = setTimeout(() => store.lock(), 90000)
        post('noise', base64(channel.handshake()!))
    } catch (err) {
        if (epoch === generation) store.lock()
        throw err
    }
}
function rpc(verb: 'list' | 'fill' | 'save', args: object) {
    if (phase !== 'ready' || !channel || Date.now() >= store.deadline) {
        store.lock()
        throw Error('Locked')
    }
    store.touch()
    const id = crypto.randomUUID()
    const frame = channel.seal({ id, verb, ...args })
    return new Promise<any>((resolve, reject) => {
        const timer = setTimeout(() => store.lock(), 30000)
        requests.set(id, {
            ok: (v) => {
                clearTimeout(timer)
                resolve(v)
            },
            fail: () => {
                clearTimeout(timer)
                reject(Error('Request denied'))
            },
        })
        try {
            post('frame', frame)
        } catch {
            store.lock()
        }
    })
}
browser.alarms.onAlarm.addListener((a) => {
    if (a.name === 'lock-check' && phase === 'ready' && Date.now() >= store.deadline) store.lock()
})
async function documentContext() {
    const [tab] = await browser.tabs.query({ active: true, lastFocusedWindow: true })
    if (!tab?.id) throw Error('Unsupported origin')
    selectionTab = tab.id
    const frame = await browser.webNavigation.getFrame({ tabId: tab.id, frameId: 0 })
    const origin = canonicalOrigin(frame?.url ?? '')
    if (!origin || (tab.url && canonicalOrigin(tab.url) !== origin) || !frame) throw Error('Unverified frame')
    const probe: any = await browser.tabs.sendMessage(tab.id, { type: 'probe' }, { frameId: 0 })
    if (typeof probe?.documentToken !== 'string') throw Error('Document unavailable')
    return {
        tabId: tab.id,
        origin,
        frameId: 0,
        documentId: (frame as { documentId?: string }).documentId,
        documentToken: probe.documentToken,
        formToken: probe.formToken,
        fields: probe.fields as string[],
    }
}
async function route(m: any, s: browser.Runtime.MessageSender) {
    if (s.id !== browser.runtime.id) throw Error('Untrusted caller')
    const popup = s.url === browser.runtime.getURL('popup/index.html')
    if (!popup && (s.frameId !== 0 || !s.tab?.active || !canonicalOrigin(s.url ?? '')))
        throw Error('Untrusted frame')
    if (!popup && m.type === 'inline') return (await browser.storage.local.get('inline')).inline !== false
    if (!popup && m.type === 'show') return browser.action.openPopup()
    if (phase === 'ready' && Date.now() >= store.deadline) store.lock()
    if (popup) {
        if (m.type === 'state') return { phase, words: phase === 'compare' ? channel?.words : undefined }
        if (m.type === 'connect') return connect()
        if (m.type === 'approve' && m.words === channel?.words) return approve()
        if (m.type === 'lock') {
            store.lock()
            return
        }
    }
    const epoch = generation
    const nav = navigation
    const context = await documentContext()
    if (epoch !== generation || nav !== navigation) throw Error('Document changed')
    if (!popup) {
        if (
            m.type !== 'save' ||
            m.documentToken !== context.documentToken ||
            s.tab?.id !== context.tabId ||
            canonicalOrigin(s.url!) !== context.origin
        )
            throw Error('Invalid save')
        await rpc('save', { context, value: m.value })
        return true
    }
    if (m.type === 'list') {
        const result = await rpc('list', { context, vault: m.vault })
        if (nav !== navigation || epoch !== generation) throw Error('Document changed')
        choices.clear()
        if (
            !Array.isArray(result.items) ||
            result.items.length > 500 ||
            !Array.isArray(result.vaults) ||
            typeof result.vault !== 'string'
        )
            throw Error('Invalid list')
        const items = result.items.map((item: Record<string, unknown>) => {
            if (
                typeof item.handle !== 'string' ||
                typeof item.title !== 'string' ||
                typeof item.username !== 'string'
            )
                throw Error('Invalid candidate')
            const token = crypto.randomUUID()
            choices.set(token, {
                handle: item.handle,
                vault: result.vault,
                documentToken: context.documentToken,
                tabId: context.tabId,
                expires: Date.now() + 30000,
            })
            return {
                handle: token,
                title: item.title,
                username: item.username,
                favorite: item.favorite === true,
            }
        })
        const vaults = result.vaults.map((v: { id: string; name: string }) => ({ id: v.id, name: v.name }))
        return { items, vaults, vault: result.vault, context }
    }
    if (
        m.type !== 'release' ||
        (m.action === 'fill' && m.context.formToken !== context.formToken) ||
        m.context.documentToken !== context.documentToken ||
        m.context.tabId !== context.tabId ||
        m.context.origin !== context.origin
    )
        throw Error('Document changed')
    const choice = choices.get(m.handle)
    choices.delete(m.handle)
    if (
        !choice ||
        choice.vault !== m.vault ||
        choice.tabId !== context.tabId ||
        choice.documentToken !== context.documentToken ||
        choice.expires <= Date.now()
    )
        throw Error('Selection expired')
    const fields: string[] = m.fields
    if (
        !Array.isArray(fields) ||
        !fields.length ||
        fields.some((f) => !['username', 'password', 'totp'].includes(f))
    )
        throw Error('Invalid selection')
    if (!['copy', 'fill', 'display'].includes(m.action)) throw Error('Invalid operation')
    const send = (type: string, extra = {}) =>
        browser.tabs.sendMessage(
            context.tabId,
            { type, documentToken: context.documentToken, formToken: context.formToken, ...extra },
            { frameId: 0 },
        )
    if (m.action === 'fill' && (fields.some((f) => !context.fields.includes(f)) || !(await send('select'))))
        throw Error('Focus a matching field')
    const values = await rpc('fill', {
        context,
        fields,
        handle: choice.handle,
        action: m.action,
        vault: m.vault,
    })
    const after = await documentContext()
    if (phase === 'ready' && Date.now() >= store.deadline) store.lock()
    if (
        nav !== navigation ||
        after.documentToken !== context.documentToken ||
        after.tabId !== context.tabId ||
        after.origin !== context.origin ||
        epoch !== generation ||
        phase !== 'ready'
    )
        throw Error('Session changed')
    const selected = Object.fromEntries(fields.map((f) => [f, values[f]]))
    if (m.action === 'fill') {
        if (!(await send('fill', { values: selected, fields, origin: context.origin })))
            throw Error('Document changed')
        return true
    }
    return { ...selected, expiresAt: values.expiresAt }
}
browser.runtime.onMessage.addListener((m: any, s: browser.Runtime.MessageSender) => route(m, s))
