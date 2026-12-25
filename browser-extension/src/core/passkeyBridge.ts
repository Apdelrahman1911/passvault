import { getDomain } from 'tldts'
import { canonicalOrigin } from './originMatcher.ts'

export function validRp(origin: string, rp: string) {
    const verified = canonicalOrigin(origin)
    if (!verified || typeof rp !== 'string' || !/^[a-z0-9.-]+$/.test(rp) || !canonicalOrigin('https://' + rp))
        return false
    const host = new URL(verified).hostname
    const registrable = getDomain(host, { allowPrivateDomains: true })
    if (!registrable) return false
    const hostWithinRp = host === rp || host.endsWith('.' + rp)
    const rpWithinRegistrable = rp === registrable || rp.endsWith('.' + registrable)
    return hostWithinRp && rpWithinRegistrable
}
function validChallenge(value: unknown): boolean {
    if (
        typeof value !== 'string' ||
        value.length < 22 ||
        value.length > 1366 ||
        !/^[A-Za-z0-9_-]+$/.test(value)
    )
        return false
    try {
        const encoded = value.replace(/-/g, '+').replace(/_/g, '/')
        const bytes = atob(encoded)
        return bytes.length >= 16 && bytes.length <= 1024 && btoa(bytes).replace(/=+$/, '') === encoded
    } catch {
        return false
    }
}
type ProxyAPI = Partial<
    Record<'attach' | 'detach' | 'completeCreateRequest' | 'completeGetRequest', unknown>
> & {
    onCreateRequest?: { addListener?: unknown }
    onGetRequest?: { addListener?: unknown }
    onRequestCanceled?: { addListener?: unknown }
}
export function supportsPasskeys(api: ProxyAPI | undefined) {
    return (
        !!api &&
        [
            api.attach,
            api.detach,
            api.completeCreateRequest,
            api.completeGetRequest,
            api.onCreateRequest?.addListener,
            api.onGetRequest?.addListener,
            api.onRequestCanceled?.addListener,
        ].every((f) => typeof f === 'function')
    )
}
export interface Ceremony {
    type: 'create' | 'get'
    requestId: number
    rpId: string
    origin: string
    requestDetailsJson: string
}
// The native caller supplies independently authenticated ceremony origin and UV capability.
// A browser proxy event carries options and an opaque ID, but by itself cannot bind an active tab to that event.
export function brokerCeremony(request: Ceremony, enabled: boolean, api: ProxyAPI | undefined) {
    if (!enabled || !supportsPasskeys(api)) throw Error('Unsupported ceremony')
    return validateCeremony(request)
}

export function validateCeremony(request: Ceremony) {
    if (canonicalOrigin(request.origin) !== request.origin || !validRp(request.origin, request.rpId))
        throw Error('Unsupported ceremony')
    if (
        !['create', 'get'].includes(request.type) ||
        !Number.isSafeInteger(request.requestId) ||
        request.requestId < 0 ||
        typeof request.requestDetailsJson !== 'string' ||
        request.requestDetailsJson.length > 60000
    )
        throw Error('Invalid request')
    const options = JSON.parse(request.requestDetailsJson)
    if (!options || typeof options !== 'object' || Array.isArray(options)) throw Error('Invalid options')
    const rp = (request.type === 'create' ? options.rp?.id : options.rpId) ?? new URL(request.origin).hostname
    if (rp !== request.rpId || !validChallenge(options.challenge)) throw Error('Unbound request')
    return { ...request, origin: canonicalOrigin(request.origin), verb: 'ceremony' }
}
