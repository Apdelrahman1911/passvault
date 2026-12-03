import { wordlist } from '@scure/bip39/wordlists/english.js'
export function randomIndex(size: number) {
    if (!Number.isInteger(size) || size < 1 || size > 65536) throw RangeError()
    const ceiling = 65536 - (65536 % size)
    const sample = new Uint16Array(1)
    do {
        crypto.getRandomValues(sample)
    } while (sample[0] >= ceiling)
    return sample[0] % size
}
function generate(pool: string | string[], length: number, min: number, max: number, separator: string) {
    if (!Number.isInteger(length) || length < min || length > max) throw RangeError()
    return Array.from({ length }, () => pool[randomIndex(pool.length)]).join(separator)
}
export const password = (length = 24) =>
    generate('ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#$%&*-_=+', length, 12, 128, '')
export const passphrase = (length = 6) => generate(wordlist, length, 5, 20, '-')
