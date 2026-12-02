import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
for (const family of ['chrome', 'edge', 'firefox', 'safari'])
    test(family + ' manifest and native host allowlist', async () => {
        const m = JSON.parse(await readFile('manifests/' + family + '.manifest.json'))
        assert.equal(m.manifest_version, 3)
        assert.ok(m.permissions.includes('nativeMessaging'))
        assert.deepEqual(m.content_scripts[0].matches, ['https://*/*'])
        assert.equal(m.content_scripts[0].all_frames, false)
        assert.equal(
            m.content_security_policy.extension_pages,
            "script-src 'self'; object-src 'none'; connect-src 'none'",
        )
        assert.equal(m.action.default_popup, 'popup/index.html')
        assert.ok(m.background.scripts || m.background.service_worker)
        if (family === 'safari') return
        for (const os of ['linux', 'macos', 'windows']) {
            const n = JSON.parse(
                await readFile('native-host/com.passvault.native_messaging.' + family + '.' + os + '.json'),
            )
            assert.equal(n.type, 'stdio')
            if (family === 'firefox')
                assert.deepEqual(n.allowed_extensions, [m.browser_specific_settings.gecko.id])
            else assert.deepEqual(n.allowed_origins, ['chrome-extension://__EXTENSION_ID__/'])
        }
    })
