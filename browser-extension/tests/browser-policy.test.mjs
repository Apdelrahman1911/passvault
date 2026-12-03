import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import test from 'node:test'
import { brokerCeremony } from '../src/core/passkeyBridge.ts'
import { fitsNativeEnvelope } from '../src/core/nativeProtocol.ts'
import { profiles } from '../../app-desktop/native-messaging/manifests/generate.mjs'

const listener = { addListener() {} }
const proxy = {
    attach() {},
    detach() {},
    completeCreateRequest() {},
    completeGetRequest() {},
    onCreateRequest: listener,
    onGetRequest: listener,
    onRequestCanceled: listener,
}
for (const type of ['create', 'get']) {
    function ceremony(origin, rpId, optionsRp = rpId) {
        const rp = type === 'create' ? { rp: { id: optionsRp } } : { rpId: optionsRp }
        return {
            type,
            requestId: 7,
            origin,
            rpId,
            requestDetailsJson: JSON.stringify({ challenge: 'AAAAAAAAAAAAAAAAAAAAAA', ...rp }),
        }
    }
    test(type + ' binds a secure origin, registrable RP and browser options', () => {
        const origin = 'https://login.example.co.uk'
        assert.equal(brokerCeremony(ceremony(origin, 'example.co.uk'), true, proxy).origin, origin)
        for (const challenge of ['abc', 'A'.repeat(21) + 'B', 'A'.repeat(1367)]) {
            const request = ceremony(origin, 'example.co.uk')
            const options = JSON.parse(request.requestDetailsJson)
            request.requestDetailsJson = JSON.stringify({ ...options, challenge })
            assert.throws(() => brokerCeremony(request, true, proxy), /Unbound request/)
        }
        for (const [site, rp] of [
            ['http://login.example.co.uk', 'example.co.uk'],
            [origin, 'co.uk'],
            ['https://tenant.github.io', 'github.io'],
            ['https://127.0.0.1', '127.0.0.1'],
            ['https://[::1]', '[::1]'],
            ['https://notexample.org', 'example.org'],
        ])
            assert.throws(() => brokerCeremony(ceremony(site, rp), true, proxy), /Unsupported ceremony/)
        assert.throws(
            () => brokerCeremony(ceremony(origin, 'example.co.uk', 'other.org'), true, proxy),
            /Unbound request/,
        )
    })
    test(type + ' requires native enablement and every proxy capability', () => {
        const r = ceremony('https://example.org', 'example.org')
        assert.throws(() => brokerCeremony(r, false, proxy), /Unsupported ceremony/)
        for (const key of Object.keys(proxy))
            assert.throws(
                () => brokerCeremony(r, true, { ...proxy, [key]: undefined }),
                /Unsupported ceremony/,
            )
    })
}
for (const family of ['chrome', 'edge', 'firefox', 'safari']) {
    test(family + ' declares only the reviewed MV3 capabilities and script sources', async () => {
        const m = JSON.parse(
            await readFile(new URL('../manifests/' + family + '.manifest.json', import.meta.url)),
        )
        assert.equal(m.manifest_version, 3)
        assert.deepEqual(m.permissions.sort(), [
            'activeTab',
            'alarms',
            'clipboardWrite',
            'nativeMessaging',
            'storage',
            'webNavigation',
        ])
        for (const key of ['optional_permissions', 'host_permissions', 'optional_host_permissions'])
            assert.deepEqual(m[key] ?? [], [])
        assert.deepEqual(m.content_security_policy, {
            extension_pages: "script-src 'self'; object-src 'none'; connect-src 'none'",
        })
        assert.deepEqual(m.content_scripts, [
            { matches: ['https://*/*'], js: ['content.js'], all_frames: false, run_at: 'document_idle' },
        ])
        assert.deepEqual(
            m.background,
            ['chrome', 'edge'].includes(family)
                ? { service_worker: 'background.js' }
                : { scripts: ['background.js'] },
        )
        if (family === 'firefox')
            assert.equal(m.browser_specific_settings.gecko.id, profiles.production.firefox)
    })
}
test('assigned native principals are valid and unique across profiles and browsers', () => {
    const assigned = []
    for (const profile of Object.values(profiles)) {
        for (const [family, id] of Object.entries(profile)) {
            if (family !== 'firefox' && id === null) continue // Chromium store IDs await assignment.
            assert.match(id, family === 'firefox' ? /^[\w.-]+@[\w.-]+$/ : /^[a-p]{32}$/)
            assigned.push(id)
        }
    }
    assert.equal(new Set(assigned).size, assigned.length)
})
test('extension measures UTF-8 JSON bytes at the inclusive envelope limit', () => {
    const msg = { type: 'frame', data: 'é' }
    msg.data += 'x'.repeat(65536 - Buffer.byteLength(JSON.stringify(msg)))
    assert.ok(fitsNativeEnvelope(msg))
    msg.data += 'x'
    assert.equal(fitsNativeEnvelope(msg), false)
})
