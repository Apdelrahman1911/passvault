import { test } from 'node:test'
import assert from 'node:assert/strict'
import { base64, unbase64, generateIdentity, comparison, NativeProtocol } from '../src/core/nativeProtocol.ts'
function peers(options = {}) {
    const s = generateIdentity(),
        r = generateIdentity()
    const a = new NativeProtocol(true, s, 'chrome', 'id', options.pin ?? base64(r.publicKey))
    const b = new NativeProtocol(false, r, options.family ?? 'chrome', 'id', base64(s.publicKey))
    b.handshake(a.handshake())
    a.handshake(b.handshake())
    b.handshake(a.handshake())
    return { a, b, s, r }
}
function session() {
    const { a, b, s, r } = peers()
    const seedA = a.approve(),
        seedB = b.approve()
    a.acceptApproval(seedB)
    b.acceptApproval(seedA)
    return { a, b, s, r }
}
test('XX binds both static keys and reaches the same six words', () => {
    const { a, b, r, s } = peers()
    assert.equal(a.peer, base64(r.publicKey))
    assert.equal(b.peer, base64(s.publicKey))
    assert.equal(a.words, b.words)
    assert.equal(a.words.split(' ').length, 6)
    assert.throws(() => a.seal({}))
    a.lock()
    b.lock()
})
test('pairing comparison matches independent 66-bit extraction', async () => {
    const { wordlist } = await import('@scure/bip39/wordlists/english.js')
    const hash = new Uint8Array(32)
    const digest = await crypto.subtle.digest(
        'SHA-256',
        new Uint8Array([...new TextEncoder().encode('PV pair'), ...hash]),
    )
    const bits = BigInt('0x' + Buffer.from(digest).toString('hex'))
    const expected = Array.from(
        { length: 6 },
        (_, i) => wordlist[Number((bits >> BigInt(245 - 11 * i)) & 2047n)],
    )
    assert.equal(comparison(hash), expected.join(' '))
})
test('prologue mismatch and revoked pin fail closed', () => {
    assert.throws(() => peers({ family: 'edge' }))
    assert.throws(() => peers({ pin: 'revoked' }))
})
test('authenticated seed exchange rejects corruption', () => {
    const { a, b } = peers()
    a.approve()
    const seed = b.approve()
    seed[0] ^= 1
    assert.throws(() => a.acceptApproval(seed))
    assert.throws(() => a.seal({}))
})
test('frames authenticate both directions and lock erases session buffers', () => {
    const { a, b, s, r } = session()
    for (let i = 0; i < 3; i++) {
        assert.deepEqual(b.open(a.seal({ i })), { i })
        assert.deepEqual(a.open(b.seal({ ok: true })), { ok: true })
    }
    const retained = a.keys
    a.lock()
    b.lock()
    for (const key of [retained, s.privateKey, r.privateKey]) assert.ok(key.every((v) => v === 0))
    assert.throws(() => a.seal({}))
    assert.throws(() => a.approve())
})
for (const mode of ['duplicate', 'gap', 'tamper', 'reflection', 'oversize'])
    test('reject ' + mode, () => {
        const { a, b } = session()
        const f = a.seal({ verb: 'list' })
        if (mode === 'duplicate') b.open(f)
        if (mode === 'gap') f.seq = '1'
        if (mode === 'tamper') {
            const bytes = unbase64(f.data)
            bytes[0] ^= 1
            f.data = base64(bytes)
        }
        if (mode === 'oversize') f.data = 'A'.repeat(90000)
        const target = mode === 'reflection' ? a : b
        assert.throws(() => target.open(f))
        assert.throws(() => target.seal({}))
    })
test('cap applies to outgoing frames and rejects noncanonical base64', () => {
    const { a } = session()
    assert.throws(() => a.seal('z'.repeat(65536)))
    assert.throws(() => unbase64('Zh=='))
})
test('outbound uint64 counter cannot wrap', () => {
    const { a } = session()
    a.sent = (1n << 64n) - 1n
    assert.equal(a.seal({}).seq, '18446744073709551615')
    assert.throws(() => a.seal({}))
})
test('Noise XX SHA-256 matches independent Cacophony wire vectors', async () => {
    const { readFile } = await import('node:fs/promises')
    const { XXHandshakeState } = await import('../vendor/noise/protocol.ts')
    const { wrapCrypto } = await import('../vendor/noise/crypto.ts')
    const { pureJsCrypto } = await import('../vendor/noise/crypto/js.ts')
    const { Uint8ArrayList } = await import('uint8arraylist')
    const v = JSON.parse(await readFile(new URL('./vectors/noise-xx.json', import.meta.url)))
    const bytes = (s) => Uint8Array.from(Buffer.from(s, 'hex'))
    const hex = (b) => Buffer.from(b.subarray()).toString('hex')
    const peer = (prefix, initiator) =>
        new XXHandshakeState({
            initiator,
            protocolName: v.protocol_name,
            prologue: bytes(v[prefix + '_prologue']),
            crypto: wrapCrypto({
                ...pureJsCrypto,
                generateX25519KeyPair: () =>
                    pureJsCrypto.generateX25519KeyPairFromSeed(bytes(v[prefix + '_ephemeral'])),
            }),
            s: pureJsCrypto.generateX25519KeyPairFromSeed(bytes(v[prefix + '_static'])),
        })
    const a = peer('init', true),
        b = peer('resp', false)
    for (const [i, step] of ['A', 'B', 'C'].entries()) {
        const vector = v.messages[i]
        const wire = (i === 1 ? b : a)['writeMessage' + step](bytes(vector.payload))
        assert.equal(hex(wire), vector.ciphertext)
        assert.equal(
            hex((i === 1 ? a : b)['readMessage' + step](new Uint8ArrayList(wire.subarray()))),
            vector.payload,
        )
    }
    assert.equal(hex(a.ss.h), v.handshake_hash)
    assert.equal(hex(b.ss.h), v.handshake_hash)
})
test('native JSON envelope cap accounts for base64 overhead before consuming sequence', () => {
    const { a, b } = session()
    assert.throws(() => a.seal('x'.repeat(50000)))
    const frame = a.seal({ verb: 'list' })
    assert.equal(frame.seq, '0')
    assert.deepEqual(b.open(frame), { verb: 'list' })
})
