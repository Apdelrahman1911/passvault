export async function totp(
    seed: Uint8Array,
    algorithm: 'SHA-1' | 'SHA-256' | 'SHA-512' = 'SHA-1',
    digits: 6 | 8 = 6,
    period = 30,
    now = Date.now(),
) {
    if (
        !['SHA-1', 'SHA-256', 'SHA-512'].includes(algorithm) ||
        ![6, 8].includes(digits) ||
        !Number.isSafeInteger(period) ||
        period <= 0 ||
        !Number.isSafeInteger(now) ||
        now < 0
    )
        throw RangeError()
    const key = await crypto.subtle.importKey(
        'raw',
        new Uint8Array(seed),
        { name: 'HMAC', hash: algorithm },
        false,
        ['sign'],
    )
    const counter = new DataView(new ArrayBuffer(8))
    counter.setBigUint64(0, BigInt(Math.floor(now / 1000 / period)))
    const mac = new Uint8Array(await crypto.subtle.sign('HMAC', key, counter))
    const number = new DataView(mac.buffer).getUint32(mac[mac.length - 1] & 15) & 0x7fffffff
    mac.fill(0)
    return String(number % 10 ** digits).padStart(digits, '0')
}
