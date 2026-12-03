import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { chmod, mkdtemp, realpath, rm } from 'node:fs/promises'
import net from 'node:net'
import { endianness } from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { setTimeout as delay } from 'node:timers/promises'
import { HOST, NativeProtocol, base64, identityFromSeed, unbase64 } from '../src/core/nativeProtocol.ts'

const launcher = fileURLToPath(
    new URL('../../app-desktop/native-messaging/launcher/passvault-native-host.mjs', import.meta.url),
)
const id = 'passvault@passvault.app'
const little = endianness() === 'LE'
function prefix(size) {
    const bytes = Buffer.alloc(4)
    new DataView(bytes.buffer, bytes.byteOffset).setUint32(0, size, little)
    return bytes
}
function send(stream, value) {
    const body = Buffer.from(JSON.stringify(value))
    stream.write(Buffer.concat([prefix(body.length), body]))
}
async function* messages(stream) {
    let buffer = Buffer.alloc(0)
    for await (const chunk of stream) {
        buffer = Buffer.concat([buffer, chunk])
        while (buffer.length >= 4) {
            const size = new DataView(buffer.buffer, buffer.byteOffset).getUint32(0, little)
            assert.ok(size > 0 && size <= 65536)
            if (buffer.length < 4 + size) break
            yield JSON.parse(buffer.subarray(4, 4 + size))
            buffer = buffer.subarray(4 + size)
        }
    }
    assert.equal(buffer.length, 0)
}
async function fixture(t) {
    const dir = await realpath(await mkdtemp(path.resolve('.relay-test-')))
    const endpoint = path.join(dir, 'broker.sock')
    const sockets = new Set()
    const children = []
    let server
    async function stop() {
        for (const socket of sockets) socket.destroy()
        if (server?.listening) await new Promise((resolve) => server.close(resolve))
    }
    t.after(async () => {
        for (const { child } of children) child.kill()
        await stop()
        await Promise.all(children.map((c) => c.closed))
        await rm(dir, { recursive: true, force: true })
    })
    return {
        stop,
        async listen() {
            server = net.createServer((socket) => {
                sockets.add(socket)
                socket.once('close', () => sockets.delete(socket))
            })
            server.listen(endpoint)
            await once(server, 'listening')
            await chmod(endpoint, 0o600)
        },
        connection: async () => (await once(server, 'connection'))[0],
        launch() {
            const child = spawn(process.execPath, [launcher, path.join(dir, HOST + '.json'), id], {
                env: { ...process.env, PASSVAULT_SOCKET_DIR: dir },
                stdio: ['pipe', 'pipe', 'inherit'],
            })
            const instance = { child, closed: once(child, 'close'), output: messages(child.stdout) }
            children.push(instance)
            return instance
        },
    }
}

test('absent broker yields a framed desktop_not_running and clean EOF', { timeout: 5000 }, async (t) => {
    const f = await fixture(t)
    const { output, closed } = f.launch()
    assert.deepEqual((await output.next()).value, { error: 'desktop_not_running' })
    assert.equal((await output.next()).done, true)
    assert.deepEqual(await closed, [0, null])
})
for (const fromBrowser of [true, false]) {
    test('relay byte boundary from ' + (fromBrowser ? 'browser' : 'broker'), { timeout: 5000 }, async (t) => {
        const f = await fixture(t)
        await f.listen()
        const connected = f.connection()
        const { child, output, closed } = f.launch()
        const socket = await connected
        const input = fromBrowser ? child.stdin : socket
        const receiver = fromBrowser ? messages(socket) : output
        for (const size of [65535, 65536]) {
            const msg = { data: 'é' }
            msg.data += 'a'.repeat(size - Buffer.byteLength(JSON.stringify(msg)))
            send(input, msg)
            assert.deepEqual((await receiver.next()).value, msg)
        }
        input.write(prefix(65537)) // Only the header; rejection must precede any read of the body.
        assert.deepEqual((await output.next()).value, { error: 'invalid_length' })
        assert.equal((await output.next()).done, true)
        assert.deepEqual(await closed, [0, null])
    })
}

function event() {
    const callbacks = []
    return { addListener: (fn) => callbacks.push(fn), emit: (...args) => callbacks.map((fn) => fn(...args)) }
}
async function background(t, f) {
    const storage = {}
    const origin = 'https://login.example.org'
    const runtime = {
        id,
        onConnect: event(),
        onMessage: event(),
        getURL: (file) => 'moz-extension://fixture/' + file,
        connectNative(name) {
            assert.equal(name, HOST)
            const { child, output } = f.launch()
            const port = {
                onMessage: event(),
                onDisconnect: event(),
                postMessage: (msg) => send(child.stdin, msg),
                disconnect: () => child.stdin.end(),
            }
            void (async () => {
                for await (const msg of output) port.onMessage.emit(msg)
                port.onDisconnect.emit()
            })()
            return port
        },
    }
    const browser = {
        runtime,
        webNavigation: {
            onCommitted: event(),
            onHistoryStateUpdated: event(),
            getFrame: async () => ({ url: origin }),
        },
        tabs: {
            onActivated: event(),
            query: async () => [{ id: 1, url: origin }],
            sendMessage: async (_tab, msg, options) => {
                if (msg.type === 'clear') return
                assert.equal(options.frameId, 0)
                return { documentToken: 'document', formToken: 'form', fields: ['password'] }
            },
        },
        storage: {
            local: {
                get: async () => ({ ...storage }),
                set: async (values) => Object.assign(storage, values),
            },
        },
        alarms: { onAlarm: event(), create: async () => {} },
    }
    // Supply the same encrypted identity record on each load, as persisted IndexedDB would.
    const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, [
        'encrypt',
        'decrypt',
    ])
    const iv = crypto.getRandomValues(new Uint8Array(12))
    const box = await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, new Uint8Array(32).fill(3))
    function request(result) {
        const req = { result }
        queueMicrotask(() => req.onsuccess())
        return req
    }
    const db = {
        transaction: () => ({ objectStore: () => ({ get: () => request({ key, iv, box }) }) }),
        close() {},
    }
    Object.assign(globalThis, {
        chrome: browser,
        browser,
        FAMILY: 'firefox',
        indexedDB: { open: () => request(db) },
    })
    await import('../src/background.ts')
    const route = (msg, sender = { id, url: runtime.getURL('popup/index.html') }) =>
        runtime.onMessage.emit(msg, sender)[0]
    t.after(() => route({ type: 'lock' }))
    return {
        route,
        storage,
        async phase(expected) {
            for (let i = 0; i < 200; i++) {
                const state = await route({ type: 'state' })
                if (state.phase === expected) return state
                await delay(10)
            }
            assert.fail('Background never reached ' + expected)
        },
    }
}
test(
    'background pairs, resolves candidates, revokes pending work on disconnect and lock, and reconnects',
    { timeout: 15000 },
    async (t) => {
        const f = await fixture(t)
        await f.listen()
        const app = await background(t, f)
        const restoredSeeds = []
        const decrypt = crypto.subtle.decrypt.bind(crypto.subtle)
        t.mock.method(crypto.subtle, 'decrypt', async (...args) => {
            const seed = await decrypt(...args)
            restoredSeeds.push(new Uint8Array(seed))
            return seed
        })
        const clientKeyBuffers = []
        const accept = NativeProtocol.prototype.acceptApproval
        t.mock.method(NativeProtocol.prototype, 'acceptApproval', function (frame) {
            accept.call(this, frame)
            if (this.direction === 0) clientKeyBuffers.push(this.keys)
        })
        let browserPin
        async function connect(first) {
            const connected = f.connection()
            await app.route({ type: 'connect' })
            const socket = await connected
            const incoming = messages(socket)
            const read = async (type) => {
                const { value } = await incoming.next()
                assert.equal(value?.type, type)
                return value.data
            }
            const identity = identityFromSeed(new Uint8Array(32).fill(7))
            const broker = new NativeProtocol(false, identity, 'firefox', id, browserPin)
            broker.handshake(unbase64(await read('noise')))
            send(socket, { type: 'noise', data: base64(broker.handshake()) })
            broker.handshake(unbase64(await read('noise')))
            browserPin = broker.peer
            if (first) {
                const { words } = await app.phase('compare')
                assert.equal(words, broker.words)
                await app.route({ type: 'approve', words })
            }
            send(socket, { type: 'approval', data: base64(broker.approve()) })
            broker.acceptApproval(unbase64(await read('approval')))
            await app.phase('ready')
            assert.equal(app.storage.peerPin, base64(identity.publicKey))
            return {
                request: async () => broker.open(await read('frame')),
                send: (msg) => send(socket, { type: 'frame', data: broker.seal(msg) }),
            }
        }
        const session = await connect(true)
        assert.equal(restoredSeeds.length, 1)
        assert.ok(restoredSeeds[0].every((byte) => byte === 0))
        const list = app.route({ type: 'list', vault: 'v', searchQuery: 'fixture', cursor: 'page', limit: 5 })
        const query = await session.request()
        assert.equal(query.verb, 'list')
        assert.equal(query.context.origin, 'https://login.example.org')
        assert.deepEqual(
            [query.vault, query.searchQuery, query.cursor, query.limit],
            ['v', 'fixture', 'page', 5],
        )
        session.send({
            verb: 'reply',
            id: query.id,
            ok: true,
            value: {
                vault: 'v',
                vaults: [
                    { id: 'v', name: 'Fixture vault' },
                    { id: 'other', name: 'Other vault' },
                ],
                capabilities: { copySecret: true, passkeys: true, candidatePaging: true },
                nextCursor: 'next',
                items: [
                    { handle: 'native', title: 'Fixture', username: 'alice' },
                    { handle: 'unused', title: 'Unused', username: 'bob' },
                ],
            },
        })
        const { items, context, vaults, nextCursor } = await list
        assert.notEqual(items[0].handle, 'native')
        assert.equal(vaults.length, 2)
        assert.equal(nextCursor, 'next')
        const passkeyList = app.route({ type: 'passkey.list', context })
        const listing = await session.request()
        assert.equal(listing.verb, 'passkeyList')
        assert.equal(listing.rpId, 'login.example.org')
        session.send({
            verb: 'reply',
            id: listing.id,
            ok: true,
            value: { items: [{ name: 'Fixture passkey', extra: 'discarded' }] },
        })
        assert.deepEqual(await passkeyList, [{ name: 'Fixture passkey' }])
        const sender = { id, url: context.origin + '/login', tab: { id: 1, active: true }, frameId: 0 }
        for (const [type, native] of [
            ['create', 'passkeyCreate'],
            ['get', 'passkeyGet'],
        ]) {
            const message = {
                type: 'passkey.' + type,
                documentToken: context.documentToken,
                origin: context.origin,
                rpId: 'example.org',
                requestId: 7,
                requestDetailsJson: JSON.stringify({
                    ...(type === 'create' ? { rp: { id: 'example.org' } } : { rpId: 'example.org' }),
                    challenge: 'AAAAAAAAAAAAAAAAAAAAAA',
                }),
            }
            await assert.rejects(app.route(message, { ...sender, frameId: 1 }), /Untrusted frame/)
            await assert.rejects(
                app.route(message, { ...sender, url: 'https://other.example.org' }),
                /unavailable/,
            )
            await assert.rejects(app.route({ ...message, documentToken: 'old' }, sender), /unavailable/)
            await assert.rejects(
                app.route({ ...message, origin: 'https://example.org' }, sender),
                /Invalid passkey caller/,
            )
            await assert.rejects(
                app.route({ ...message, rpId: 'login.example.org' }, sender),
                /Unbound request/,
            )
            const pending = app.route(message, sender)
            const ceremony = await session.request()
            assert.equal(ceremony.verb, native)
            assert.equal(ceremony.rpId, message.rpId)
            assert.equal(ceremony.context.origin, context.origin)
            assert.equal(ceremony.requestDetailsJson, message.requestDetailsJson)
            session.send({
                verb: 'reply',
                id: ceremony.id,
                ok: true,
                value: { requestId: message.requestId, responseJson: '{}', extra: 'discarded' },
            })
            assert.deepEqual(await pending, { requestId: message.requestId, responseJson: '{}' })
        }
        const release = {
            type: 'release',
            action: 'copy',
            fields: ['password'],
            vault: 'v',
            handle: items[0].handle,
            context,
        }
        await assert.rejects(
            app.route(
                { ...release, action: 'fill' },
                {
                    id,
                    url: 'https://other.example.org',
                    tab: { id: 1, active: true },
                    frameId: 1,
                },
            ),
            /Untrusted frame/,
        )
        await assert.rejects(app.route({ ...release, action: 'display' }), /Invalid selection/)
        const resolved = app.route(release)
        const copy = await session.request()
        assert.equal(copy.verb, 'copySecret')
        assert.equal(copy.handle, 'native')
        session.send({
            verb: 'reply',
            ok: true,
            id: copy.id,
            value: { copied: true, clearAfterSeconds: 15, password: 'fixture-only' },
        })
        assert.deepEqual(await resolved, { copied: true, clearAfterSeconds: 15 })
        async function pending(session) {
            const result = assert.rejects(app.route({ type: 'list' }), /Request denied/)
            const query = await session.request()
            assert.equal(query.verb, 'list')
            return { result, id: query.id }
        }
        const interrupted = await pending(session)
        await f.stop()
        await interrupted.result
        await app.phase('locked')
        assert.ok(clientKeyBuffers[0].every((byte) => byte === 0))
        await f.listen()
        const restarted = await connect(false)
        assert.ok(clientKeyBuffers[1].some((byte) => byte !== 0))
        await assert.rejects(app.route({ ...release, handle: items[1].handle }), /Selection expired/)
        const revoked = await pending(restarted)
        restarted.send({ verb: 'locked' })
        await revoked.result
        await app.phase('locked')
        assert.ok(clientKeyBuffers[1].every((byte) => byte === 0))

        await t.test('a pending reply after the inactivity deadline locks the session', async (t) => {
            const active = await connect(false)
            const expired = await pending(active)
            const late = Date.now() + 6 * 60_000
            t.mock.method(Date, 'now', () => late)
            active.send({ verb: 'reply', id: expired.id, ok: true, value: {} })
            await expired.result
            await app.phase('locked')
        })

        await t.test('Safari uses one-shot messages and ignores a reply after lock', async () => {
            globalThis.FAMILY = 'safari'
            const runtime = globalThis.browser.runtime
            let reply
            runtime.connectNative = () => assert.fail('Safari opened a persistent port')
            runtime.sendNativeMessage = (name, envelope) => {
                assert.equal(name, HOST)
                assert.equal(envelope.type, 'noise')
                return new Promise((resolve) => {
                    reply = resolve
                })
            }
            await app.route({ type: 'connect' })
            assert.equal(typeof reply, 'function')
            await app.route({ type: 'lock' })
            reply({ type: 'noise', data: '' })
            await delay(0)
            await app.phase('locked')
        })
    },
)
