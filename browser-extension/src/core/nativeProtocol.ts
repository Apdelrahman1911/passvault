import { XXHandshakeState, type CipherState } from '../../vendor/noise/protocol.ts'
import { pureJsCrypto } from '../../vendor/noise/crypto/js.ts'
import { wrapCrypto } from '../../vendor/noise/crypto.ts'
import { Uint8ArrayList } from 'uint8arraylist'
import { encode } from 'cborg'
import { hkdf } from '@noble/hashes/hkdf.js'
import { sha256 } from '@noble/hashes/sha2.js'
import { concatBytes } from '@noble/hashes/utils.js'
import { xchacha20poly1305 } from '@noble/ciphers/chacha.js'
import { wordlist } from '@scure/bip39/wordlists/english.js'

export const HOST = 'com.passvault.native_messaging'
const empty = new Uint8Array()
const utf8 = new TextEncoder()
const limit = 65536
export function fitsNativeEnvelope(message: object) {
    const json = JSON.stringify(message)
    return json.length <= limit && utf8.encode(json).byteLength <= limit
}
export const generateIdentity = pureJsCrypto.generateX25519KeyPair
export const identityFromSeed = pureJsCrypto.generateX25519KeyPairFromSeed
export function base64(bytes: Uint8Array) {
    let value = ''
    for (const byte of bytes) value += String.fromCharCode(byte)
    return btoa(value)
}
export function unbase64(value: unknown) {
    if (typeof value !== 'string' || value.length > 4 * Math.ceil(limit / 3)) throw Error('Invalid frame')
    const bytes = Uint8Array.from(atob(value), (c) => c.charCodeAt(0))
    if (bytes.length > limit || base64(bytes) !== value) throw Error('Invalid encoding')
    return bytes
}
export function comparison(hash: Uint8Array) {
    const digest = sha256(concatBytes(utf8.encode('PV pair'), hash))
    const bits = [...digest.slice(0, 9)].map((b) => b.toString(2).padStart(8, '0')).join('')
    return Array.from({ length: 6 }, (_, i) => wordlist[parseInt(bits.slice(i * 11, i * 11 + 11), 2)]).join(
        ' ',
    )
}
export class NativeProtocol {
    private readonly xx: XXHandshakeState
    private split?: [CipherState, CipherState]
    private seed?: Uint8Array
    private keys?: Uint8Array
    private step = 0
    private sent = 0n
    private received = 0n
    private readonly direction: number
    constructor(
        initiator: boolean,
        identity: ReturnType<typeof generateIdentity>,
        family: string,
        id: string,
        private readonly pin?: string,
    ) {
        this.direction = initiator ? 0 : 1
        this.xx = new XXHandshakeState({
            crypto: wrapCrypto(pureJsCrypto),
            initiator,
            s: identity,
            protocolName: 'Noise_XX_25519_ChaChaPoly_SHA256',
            prologue: encode([1, family, id, HOST]),
        })
    }
    get peer() {
        return this.xx.rs && base64(this.xx.rs.subarray())
    }
    get words() {
        return this.step === 3 ? comparison(this.xx.ss.h) : undefined
    }
    handshake(input?: Uint8Array) {
        try {
            const write = this.step % 2 === this.direction
            if (this.step >= 3 || write !== (input === undefined)) throw Error('Unexpected handshake')
            const state = this.xx
            const index = this.step++
            let output: Uint8Array | undefined
            if (input === undefined) {
                const fn = [state.writeMessageA, state.writeMessageB, state.writeMessageC][index]
                output = fn.call(state, empty).subarray().slice()
            } else {
                if (input.length !== [32, 96, 64][index]) throw Error('Invalid handshake length')
                const fn = [state.readMessageA, state.readMessageB, state.readMessageC][index]
                if (fn.call(state, new Uint8ArrayList(input)).byteLength) throw Error('Unexpected payload')
            }
            if (this.pin !== undefined && this.peer !== undefined && this.pin !== this.peer)
                throw Error('Peer identity changed')
            if (this.step === 3) this.split = state.ss.split()
            return output
        } catch (err) {
            this.lock()
            throw err
        }
    }
    // Called only after the local comparison UI approves or the exact saved pin matches.
    approve() {
        if (!this.split || this.seed) throw Error('Unexpected approval')
        this.seed = crypto.getRandomValues(new Uint8Array(32))
        return this.split[this.direction].encryptWithAd(empty, this.seed).subarray().slice()
    }
    acceptApproval(frame: Uint8Array) {
        try {
            if (!this.split || !this.seed || frame.length !== 48) throw Error('Unexpected peer approval')
            const other = this.split[1 - this.direction].decryptWithAd(empty, frame).subarray()
            const seeds = this.direction ? concatBytes(other, this.seed) : concatBytes(this.seed, other)
            this.keys = hkdf(sha256, seeds, this.xx.ss.h, utf8.encode('PVNM1'), 96)
            seeds.fill(0)
            other.fill(0)
            this.eraseHandshake()
        } catch (err) {
            this.lock()
            throw err
        }
    }
    private cipher(direction: number, seq: bigint) {
        if (!this.keys || seq >= 1n << 64n) throw Error('Session unavailable')
        const nonce = new Uint8Array(24)
        nonce.set(this.keys.subarray(64 + 16 * direction, 80 + 16 * direction))
        new DataView(nonce.buffer).setBigUint64(16, seq)
        return xchacha20poly1305(
            this.keys.subarray(32 * direction, 32 + 32 * direction),
            nonce,
            encode([1, this.xx.ss.h, direction, seq]),
        )
    }
    seal(payload: unknown) {
        const bytes = utf8.encode(JSON.stringify(payload))
        try {
            if (bytes.length + 16 > limit) throw Error('Oversized frame')
            const seq = this.sent
            const overhead = JSON.stringify({ type: 'frame', data: { seq: String(seq), data: '' } }).length
            if (4 * Math.ceil((bytes.length + 16) / 3) + overhead > limit)
                throw Error('Oversized native envelope')
            const data = base64(this.cipher(this.direction, seq).encrypt(bytes))
            this.sent++
            return { seq: String(seq), data }
        } finally {
            bytes.fill(0)
        }
    }
    open(frame: { seq: string; data: string }) {
        try {
            if (frame.seq !== String(this.received)) throw Error('Unexpected sequence')
            const bytes = this.cipher(1 - this.direction, this.received).decrypt(unbase64(frame.data))
            try {
                this.received++
                return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))
            } finally {
                bytes.fill(0)
            }
        } catch (err) {
            this.lock()
            throw err
        }
    }
    private eraseHandshake() {
        this.xx.s?.privateKey.fill(0)
        this.xx.e?.privateKey.fill(0)
        this.xx.ss.cs.k?.fill(0)
        this.xx.ss.ck.fill(0)
        this.seed?.fill(0)
        this.seed = undefined
        this.split?.forEach((cs) => cs.k?.fill(0))
        this.split = undefined
    }
    lock() {
        this.eraseHandshake()
        this.keys?.fill(0)
        this.keys = undefined
        this.step = 4
    }
}

export interface DocumentContext {
    tabId: number
    frameId: number
    origin: string
    documentId?: string
    documentToken: string
    formToken?: string
    fields: string[]
}

type VaultRequest = { context: DocumentContext; vault: string }

export interface NativeRequests {
    list: VaultRequest & { searchQuery: string; cursor: string | null; limit: number; favoritesOnly: boolean }
    fill: VaultRequest & { handle: string; action: 'fill' | 'display'; fields: string[] }
    save: { context: DocumentContext; value: unknown }
    copySecret: VaultRequest & { handle: string }
    passkeyList: VaultRequest & { rpId: string }
    passkeyCreate: VaultRequest & PasskeyCeremony
    passkeyGet: VaultRequest & PasskeyCeremony
}

export interface PasskeyCeremony {
    rpId: string
    requestId: number
    requestDetailsJson: string
}

export interface CopySecretResult {
    copied: true
    clearAfterSeconds: number
}
