import { getDomain } from 'tldts'
import punycode from 'punycode/punycode.js'
export function canonicalOrigin(raw: string, insecureOptIn = false): string | null {
    if (typeof raw !== 'string' || !/^https?:\/\//i.test(raw) || /[\s\\\x00-\x1f]/.test(raw)) return null
    try {
        const authority = raw.slice(raw.indexOf('://') + 3).split(/[/?#]/)[0]
        if (!authority || /[@%]/.test(authority)) return null
        const url = new URL(raw)
        if (url.protocol !== 'https:' && !(insecureOptIn && url.protocol === 'http:')) return null
        const host = url.hostname
        if (
            !getDomain(host, { allowPrivateDomains: true }) ||
            host.endsWith('.') ||
            !/^[a-z0-9.-]+$/.test(host)
        )
            return null
        if (!host.split('.').every((label) => /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(label)))
            return null
        // Conservative IDN policy: allow Latin letters; reject mixed-script and invisible labels.
        if (!/^[\p{Script=Latin}0-9.-]+$/u.test(punycode.toUnicode(host))) return null
        return url.origin
    } catch {
        return null
    }
}
export function matchesOrigin(saved: string, top: string, frame: string, insecureOptIn = false) {
    const origin = canonicalOrigin(saved, insecureOptIn)
    return (
        origin !== null &&
        origin === canonicalOrigin(top, insecureOptIn) &&
        origin === canonicalOrigin(frame, insecureOptIn)
    )
}
