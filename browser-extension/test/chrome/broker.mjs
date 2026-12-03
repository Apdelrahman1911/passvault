// Test-only broker behind the desktop package’s native stdio relay.
import { writeFileSync } from 'node:fs'
import { NativeProtocol, identityFromSeed, unbase64, base64 } from '../../src/core/nativeProtocol.ts'
export async function serve(socket, id, marker) {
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
            const value =
                request.verb === 'list'
                    ? {
                          vault: 'test',
                          vaults: [{ id: 'test', name: 'Fixture' }],
                          items: [
                              { handle: 'item', title: 'Example', username: 'alice', favorite: true },
                              { handle: 'deny', title: 'Deny', username: 'bob', favorite: false },
                              { handle: 'hold', title: 'Hold', username: 'carol', favorite: false },
                          ],
                      }
                    : { username: 'alice', password: 'fixture-only' }
            const reply = () =>
                send(
                    'frame',
                    channel.seal({ verb: 'reply', id: request.id, ok: request.handle !== 'deny', value }),
                )
            if (request.handle === 'hold') {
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
