import { test } from 'node:test'
import assert from 'node:assert/strict'
import { matchesOrigin, canonicalOrigin } from '../src/core/originMatcher.ts'
import { password, passphrase, randomIndex } from '../src/core/generator.ts'
import { totp } from '../src/core/totp.ts'
import { validRp, brokerCeremony } from '../src/core/passkeyBridge.ts'
import { SessionStore } from '../src/core/sessionStore.ts'
const site = 'https://example.co.uk'
for (const invalid of [
    'http://example.co.uk',
    'https://www.example.co.uk',
    'https://example.co.uk:444',
    'https://user@example.co.uk',
    'https://@example.co.uk',
    'https://example.co.uk.evil.com',
    'data:text/html,x',
    'https://127.1',
    'https://co.uk',
    'https://github.io',
    'https://еxample.co.uk',
])
    test('reject ' + invalid, () => {
        assert.equal(matchesOrigin(site, site, invalid), false)
        if (!invalid.includes('www.') && !invalid.includes(':444') && !invalid.includes('.evil.com'))
            assert.equal(canonicalOrigin(invalid), null)
    })
test('canonical origins preserve exact host while normalizing IDNA and effective port', () => {
    assert.ok(matchesOrigin('https://bücher.de', 'https://xn--bcher-kva.de:443/a', 'https://BÜCHER.de'))
    assert.equal(canonicalOrigin('http://example.com', true), 'http://example.com')
})
test('passkeys require supported API and label-boundary RP', () => {
    assert.ok(validRp('https://bank.example.co.uk', 'example.co.uk'))
    assert.ok(validRp('https://sub.attacker.s3.amazonaws.com', 'attacker.s3.amazonaws.com'))
    assert.equal(validRp('https://attacker.s3.amazonaws.com', 'amazonaws.com'), false)
    for (const rp of ['co.uk', 'bank.co.uk', 'uk', 'example.co.uk:443', 'github.io', 'example.co.uk/path'])
        assert.equal(validRp(site, rp), false)
    assert.throws(() => brokerCeremony({ origin: site, rpId: 'example.co.uk' }, false, {}))
})
test('sampler rejects the tail and generator enforces bounds', (t) => {
    let calls = 0
    t.mock.method(crypto, 'getRandomValues', (array) => {
        array[0] = calls++ === 0 ? 65535 : 1
        return array
    })
    assert.equal(randomIndex(3), 1)
    assert.equal(calls, 2)
    assert.equal(password(128).length, 128)
    assert.equal(passphrase(5).split('-').length, 5)
    for (const n of [0, 11, 129, NaN, 12.5]) assert.throws(() => password(n))
})
for (const [i, time] of [59, 1111111109, 1111111111, 1234567890, 2000000000, 20000000000].entries()) {
    const expected = [
        ['94287082', '46119246', '90693936'],
        ['07081804', '68084774', '25091201'],
        ['14050471', '67062674', '99943326'],
        ['89005924', '91819424', '93441116'],
        ['69279037', '90698825', '38618901'],
        ['65353130', '77737706', '47863826'],
    ]
    for (const [j, algorithm] of ['SHA-1', 'SHA-256', 'SHA-512'].entries())
        test('RFC 6238 ' + algorithm + ' ' + time, async () => {
            const key = new TextEncoder().encode('1234567890'.repeat(7).slice(0, [20, 32, 64][j]))
            assert.equal(await totp(key, algorithm, 8, 30, time * 1000), expected[i][j])
        })
}
test('session filters favorites and clears vault selection on lock', () => {
    let locks = 0
    const store = new SessionStore(() => locks++)
    store.vault = 'private'
    store.favoritesOnly = true
    const item = { handle: '1', title: 'Bank', username: 'Test', favorite: true }
    assert.deepEqual(store.search([item, { ...item, favorite: false }], 'ANK'), [item])
    store.touch()
    store.lock()
    assert.equal(store.vault, '')
    assert.equal(locks, 1)
})
test('reject malformed HTTPS authority and opaque frames', () => {
    for (const raw of [
        'https:///example.com',
        'https:////example.com',
        'https://.example.com',
        'blob:https://example.com/id',
        'https://example.com./',
    ])
        assert.equal(canonicalOrigin(raw), null)
})
test('six-digit TOTP uses configured period and rejects invalid parameters', async () => {
    const key = new TextEncoder().encode('12345678901234567890')
    assert.equal(await totp(key, 'SHA-1', 6, 60, 119000), '287082')
    await assert.rejects(totp(key, 'SHA-1', 6, 0, 0))
})
test('passkey broker binds browser options to the verified RP and challenge', () => {
    const event = { addListener() {} }
    const api = {
        attach() {},
        detach() {},
        completeCreateRequest() {},
        completeGetRequest() {},
        onGetRequest: event,
        onCreateRequest: event,
        onRequestCanceled: event,
    }
    const r = {
        type: 'get',
        requestId: 7,
        origin: 'https://login.example.com',
        rpId: 'example.com',
        requestDetailsJson: '{"rpId":"example.com","challenge":"AAAAAAAAAAAAAAAAAAAAAA"}',
    }
    assert.equal(brokerCeremony(r, true, api).verb, 'ceremony')
    assert.throws(() => brokerCeremony({ ...r, rpId: 'login.example.com' }, true, api))
})
