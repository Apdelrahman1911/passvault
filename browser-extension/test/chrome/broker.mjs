// Test-only broker behind the desktop package’s native stdio relay.
import { writeFileSync } from 'node:fs'
import { NativeProtocol, identityFromSeed, unbase64, base64 } from '../../src/core/nativeProtocol.ts'
const vaults = [
    { id: 'test', name: 'Fixture' },
    { id: 'second', name: 'Second vault' },
]
const firstVault = [
    { id: 'item', title: 'Example', username: 'alice', favorite: true },
    { id: 'deny', title: 'Deny', username: 'bob', favorite: false },
    { id: 'hold', title: 'Hold', username: 'carol', favorite: false },
    ...Array.from({ length: 22 }, (_, i) => ({
        id: `extra-${i + 1}`,
        title: `Extra ${i + 1}`,
        username: 'extra',
        favorite: false,
    })),
]
export async function serve(socket, id, marker) {
    const leases = new Map()
    let timer
    const channel = new NativeProtocol(false, identityFromSeed(new Uint8Array(32).fill(7)), 'chrome', id)
    function send(type, data) {
        const body = Buffer.from(JSON.stringify({ type, data }))
        const prefix = Buffer.alloc(4)
        prefix.writeUInt32LE(body.length)
        socket.write(Buffer.concat([prefix, body]))
    }
    let first = true
    function handle({ type, data }) {
        if (type === 'noise') {
            channel.handshake(unbase64(data))
            if (first) {
                first = false
                send('noise', base64(channel.handshake()))
            } else send('approval', base64(channel.approve()))
        } else if (type === 'approval') channel.acceptApproval(unbase64(data))
        else {
            const request = channel.open(data)
            const { context, verb } = request
            const vault = request.vault || 'test'
            let value
            let ok =
                context?.origin === 'https://vault.example.org' &&
                context.frameId === 0 &&
                vaults.some((entry) => entry.id === vault)
            let selected
            if (verb === 'list') {
                leases.clear()
                const source = !ok
                    ? []
                    : vault === 'test'
                      ? firstVault
                      : [{ id: 'second-login', title: 'Second login', username: 'other', favorite: false }]
                const query = request.searchQuery.toLowerCase()
                const results = source.filter(
                    (entry) =>
                        (!request.favoritesOnly || entry.favorite) &&
                        (entry.title + ' ' + entry.username).toLowerCase().includes(query),
                )
                const start = Number(request.cursor ?? 0)
                const end = start + request.limit
                value = {
                    vault,
                    vaults,
                    capabilities: { copySecret: vault === 'test', passkeys: true, candidatePaging: true },
                    items: results.slice(start, end).map(({ id, ...entry }) => {
                        const handle = crypto.randomUUID()
                        leases.set(handle, { id, vault, documentToken: context.documentToken })
                        return { ...entry, handle, selectionId: id }
                    }),
                    nextCursor: end < results.length ? String(end) : null,
                }
                ok = true
            } else if (verb === 'passkeyList') {
                ok &&= request.rpId === 'vault.example.org'
                value = { items: [{ name: 'Fixture passkey' }] }
            } else if (verb === 'passkeyCreate' || verb === 'passkeyGet') {
                ok &&= request.rpId === 'vault.example.org'
                value = { requestId: request.requestId, responseJson: '{"id":"fixture-credential"}' }
            } else {
                selected = leases.get(request.handle)
                leases.delete(request.handle)
                ok &&= selected?.vault === vault && selected?.documentToken === context.documentToken
                ok &&= selected?.id !== 'deny' && selected?.id !== undefined
                if (verb === 'copySecret') {
                    // Include an extra test-only field to verify the background projects the receipt.
                    value = { copied: true, clearAfterSeconds: 15, password: 'fixture-only' }
                } else if (verb === 'fill' && request.action === 'display') {
                    ok &&= selected?.id === 'item'
                    value = { totp: '123456', expiresAt: Date.now() + 30_000 }
                } else if (verb === 'fill' && request.action === 'fill') {
                    value = { username: 'alice', password: 'fixture-only' }
                } else ok = false
            }
            const reply = () => send('frame', channel.seal({ verb: 'reply', id: request.id, ok, value }))
            if (selected?.id === 'hold') {
                writeFileSync(marker, 'pending')
                timer = setTimeout(reply, 1500)
            } else reply()
        }
    }
    let pending = Buffer.alloc(0)
    for await (const data of socket) {
        pending = Buffer.concat([pending, data])
        while (pending.length >= 4) {
            const size = pending.readUInt32LE()
            if (size > 65536) throw Error('Oversized')
            if (pending.length < 4 + size) break
            handle(JSON.parse(pending.subarray(4, 4 + size)))
            pending = pending.subarray(4 + size)
        }
    }

    clearTimeout(timer)
    channel.lock()
}
