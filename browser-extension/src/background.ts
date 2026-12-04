import browser from 'webextension-polyfill'
import { NativeProtocol, HOST, fitsNativeEnvelope, unbase64, base64 } from './core/nativeProtocol.ts'
import { loadIdentity } from './core/identity.ts'
import { canonicalOrigin } from './core/originMatcher.ts'
import type { CopySecretResult, DocumentContext, NativeRequests } from './core/nativeProtocol.ts'
import { validRp, validateCeremony } from './core/passkeyBridge.ts'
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
type Choice = { handle: string; vault: string; context: DocumentContext; expires: number }
const choices = new Map<string, Choice>()
let selectionTab: number | undefined
let navigation = 0
let listSequence = 0
const emptyCapabilities = { copySecret: false, passkeys: false, candidatePaging: false }
let activeList:
    { context: DocumentContext; vault: string; capabilities: typeof emptyCapabilities } | undefined
function invalidateSelection() {
    navigation++
    choices.clear()
    activeList = undefined
    if (requests.size) store.lock()
    else for (const p of popupPorts) p.postMessage({ type: 'context-changed' })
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
    activeList = undefined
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
function rpc<V extends keyof NativeRequests>(verb: V, args: NativeRequests[V]) {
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
async function documentContext(): Promise<DocumentContext> {
    const [tab] = await browser.tabs.query({ active: true, lastFocusedWindow: true })
    if (!tab?.id) throw Error('Unsupported origin')
    selectionTab = tab.id
    const frame = await browser.webNavigation.getFrame({ tabId: tab.id, frameId: 0 })
    const origin = canonicalOrigin(frame?.url ?? '')
    if (!origin || (tab.url && canonicalOrigin(tab.url) !== origin) || !frame) throw Error('Unverified frame')
    const probe: any = await browser.tabs.sendMessage(tab.id, { type: 'probe' }, { frameId: 0 })
    if (typeof probe?.documentToken !== 'string' || !Array.isArray(probe.fields))
        throw Error('Document unavailable')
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
function sameDocument(a: DocumentContext, b?: DocumentContext) {
    return (
        a.tabId === b?.tabId &&
        a.origin === b.origin &&
        a.documentId === b.documentId &&
        a.documentToken === b.documentToken &&
        a.frameId === b.frameId
    )
}

function fromDocument(sender: browser.Runtime.MessageSender, context: DocumentContext, token: unknown) {
    const documentId = (sender as { documentId?: string }).documentId
    return (
        sender.frameId === 0 &&
        sender.tab?.id === context.tabId &&
        canonicalOrigin(sender.url ?? '') === context.origin &&
        (!documentId || documentId === context.documentId) &&
        token === context.documentToken
    )
}

function boundedString(value: unknown, limit: number): value is string {
    return typeof value === 'string' && value.length <= limit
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
    function checkSession() {
        if (phase === 'ready' && Date.now() >= store.deadline) store.lock()
        if (epoch !== generation || nav !== navigation || phase !== 'ready') throw Error('Session changed')
    }
    async function checkDocument() {
        checkSession()
        if (!sameDocument(context, await documentContext())) throw Error('Document changed')
        checkSession()
    }
    checkSession()

    if (m.type === 'passkey.list' || m.type === 'passkey.create' || m.type === 'passkey.get') {
        if (
            !activeList?.capabilities.passkeys ||
            !sameDocument(context, activeList.context) ||
            (popup ? !sameDocument(context, m.context) : !fromDocument(s, context, m.documentToken))
        )
            throw Error('Passkeys unavailable')
        const vault = activeList.vault
        if (m.type === 'passkey.list' && popup) {
            const rpId = new URL(context.origin).hostname
            const value = await rpc('passkeyList', { context, vault, rpId })
            await checkDocument()
            if (!Array.isArray(value?.items) || value.items.length > 50) throw Error('Invalid passkey list')
            return value.items.map((item: { name?: unknown }) => {
                if (!boundedString(item?.name, 256)) throw Error('Invalid passkey name')
                return { name: item.name }
            })
        }
        if (
            popup ||
            m.type === 'passkey.list' ||
            m.origin !== context.origin ||
            !validRp(context.origin, m.rpId)
        )
            throw Error('Invalid passkey caller')
        const type = m.type === 'passkey.create' ? 'create' : 'get'
        const { rpId, requestId, requestDetailsJson } = validateCeremony({
            type,
            origin: context.origin,
            rpId: m.rpId,
            requestId: m.requestId,
            requestDetailsJson: m.requestDetailsJson,
        })
        const result = await rpc(type === 'create' ? 'passkeyCreate' : 'passkeyGet', {
            context,
            vault,
            rpId,
            requestId,
            requestDetailsJson,
        })
        await checkDocument()
        if (result?.requestId !== requestId || !boundedString(result.responseJson, 40_000))
            throw Error('Invalid passkey response')
        return { requestId, responseJson: result.responseJson }
    }

    if (!popup) {
        if (m.type !== 'save' || !fromDocument(s, context, m.documentToken)) throw Error('Invalid save')
        await rpc('save', { context, value: m.value })
        await checkDocument()
        return true
    }

    if (m.type === 'list') {
        const sequence = ++listSequence
        const { vault = '', searchQuery = '', cursor = null, limit = 20, favoritesOnly = false } = m
        if (
            !boundedString(vault, 256) ||
            !boundedString(searchQuery, 256) ||
            (cursor !== null && (!boundedString(cursor, 1024) || !cursor)) ||
            !Number.isInteger(limit) ||
            limit < 1 ||
            limit > 50 ||
            typeof favoritesOnly !== 'boolean'
        )
            throw Error('Invalid query')
        const result = await rpc('list', { context, vault, searchQuery, cursor, limit, favoritesOnly })
        await checkDocument()
        if (sequence !== listSequence) throw Error('List superseded')
        const capabilities = {
            copySecret: result?.capabilities?.copySecret === true,
            passkeys: result?.capabilities?.passkeys === true,
            candidatePaging: result?.capabilities?.candidatePaging === true,
        }
        const nextCursor = result?.nextCursor ?? null
        if (
            !Array.isArray(result?.items) ||
            result.items.length > limit ||
            !Array.isArray(result.vaults) ||
            result.vaults.length > 100 ||
            !boundedString(result.vault, 256) ||
            !result.vault ||
            (vault && result.vault !== vault) ||
            (nextCursor !== null &&
                (!boundedString(nextCursor, 1024) || !nextCursor || cursor === nextCursor))
        )
            throw Error('Invalid list')
        const vaultIds = new Set<string>()
        const vaults = result.vaults.map((v: { id: unknown; name: unknown }) => {
            if (!boundedString(v?.id, 256) || !v.id || vaultIds.has(v.id) || !boundedString(v.name, 256))
                throw Error('Invalid vault')
            vaultIds.add(v.id)
            return { id: v.id, name: v.name }
        })
        if (!vaultIds.has(result.vault)) throw Error('Unknown vault')
        const selectionIds = new Set<string>()
        const leases = new Map<string, Choice>()
        const items = result.items.map((item: Record<string, unknown>) => {
            if (
                !boundedString(item?.handle, 256) ||
                !item.handle ||
                !boundedString(item.title, 512) ||
                !boundedString(item.username, 512)
            )
                throw Error('Invalid candidate')
            const selectionId = item.selectionId
            if (selectionId !== undefined) {
                if (!boundedString(selectionId, 256) || !selectionId || selectionIds.has(selectionId))
                    throw Error('Invalid candidate identity')
                selectionIds.add(selectionId)
            }
            const token = crypto.randomUUID()
            leases.set(token, {
                handle: item.handle,
                vault: result.vault,
                context,
                expires: Date.now() + 30000,
            })
            return {
                handle: token,
                selectionId,
                title: item.title,
                username: item.username,
                favorite: item.favorite === true,
            }
        })
        choices.clear()
        for (const [token, lease] of leases) choices.set(token, lease)
        activeList = { context, vault: result.vault, capabilities }
        return { items, vaults, vault: result.vault, context, capabilities, nextCursor }
    }

    if (
        m.type !== 'release' ||
        !sameDocument(context, m.context) ||
        (m.action === 'fill' && m.context.formToken !== context.formToken)
    )
        throw Error('Document changed')
    const choice = choices.get(m.handle)
    const fields = m.fields
    const action = m.action
    if (
        !choice ||
        choice.vault !== m.vault ||
        !sameDocument(choice.context, context) ||
        choice.expires <= Date.now()
    )
        throw Error('Selection expired')
    if (
        !Array.isArray(fields) ||
        !fields.length ||
        new Set(fields).size !== fields.length ||
        fields.some((f) => !['username', 'password', 'totp'].includes(f)) ||
        !['copy', 'fill', 'display'].includes(action) ||
        (action === 'copy' && (fields.length !== 1 || fields[0] !== 'password')) ||
        (action === 'display' && (fields.length !== 1 || fields[0] !== 'totp'))
    )
        throw Error('Invalid selection')
    if (action === 'copy' && !activeList?.capabilities.copySecret) throw Error('Native copy unavailable')
    choices.delete(m.handle)
    const args = { context, handle: choice.handle, vault: choice.vault }
    if (action === 'copy') {
        const value = await rpc('copySecret', args)
        await checkDocument()
        if (
            value?.copied !== true ||
            !Number.isSafeInteger(value.clearAfterSeconds) ||
            value.clearAfterSeconds <= 0
        )
            throw Error('Native copy failed')
        return { copied: true, clearAfterSeconds: value.clearAfterSeconds } satisfies CopySecretResult
    }
    const send = (type: string, extra = {}) =>
        browser.tabs.sendMessage(
            context.tabId,
            { type, documentToken: context.documentToken, formToken: context.formToken, ...extra },
            { frameId: 0 },
        )
    if (action === 'fill') {
        if (fields.some((f) => !context.fields.includes(f)) || !(await send('select')))
            throw Error('Focus a matching field')
        checkSession()
    }
    const values = await rpc('fill', { ...args, fields, action })
    await checkDocument()
    if (action === 'fill') {
        const selected = Object.fromEntries(fields.map((f) => [f, values[f]]))
        if (
            !Object.values(selected).some((value) => typeof value === 'string' && value.length) ||
            !(await send('fill', { values: selected, fields, origin: context.origin }))
        )
            throw Error('Fill unavailable')
        return true
    }
    if (
        typeof values?.totp !== 'string' ||
        !/^\d{6,8}$/.test(values.totp) ||
        !Number.isSafeInteger(values.expiresAt) ||
        values.expiresAt <= Date.now()
    )
        throw Error('Code unavailable')
    return { totp: values.totp, expiresAt: values.expiresAt }
}
browser.runtime.onMessage.addListener((m: any, s: browser.Runtime.MessageSender) => route(m, s))
