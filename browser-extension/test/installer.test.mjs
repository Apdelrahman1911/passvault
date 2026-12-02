import { test } from 'node:test'
import assert from 'node:assert/strict'
import { mkdtemp, rm, readFile, access } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { execFileSync } from 'node:child_process'

test(
    'per-user Linux registration pins one signed ID and removes its manifest',
    { skip: process.platform !== 'linux' },
    async () => {
        const config = await mkdtemp(join(tmpdir(), 'passvault-installer-'))
        const manifest = join(
            config,
            'google-chrome',
            'NativeMessagingHosts',
            'com.passvault.native_messaging.json',
        )
        const run = (...args) =>
            execFileSync('python3', ['native-host/manage.py', ...args], {
                env: { ...process.env, XDG_CONFIG_HOME: config },
                stdio: 'pipe',
            })
        try {
            assert.throws(() => run('install', 'chrome', '--host', '/usr/bin/true', '--extension-id', '*'))
            const id = 'abcdefghijklmnop'.repeat(2)
            run('install', 'chrome', '--host', '/usr/bin/true', '--extension-id', id)
            assert.deepEqual(JSON.parse(await readFile(manifest)).allowed_origins, [
                'chrome-extension://' + id + '/',
            ])
            run('uninstall', 'chrome')
            await assert.rejects(access(manifest))
        } finally {
            await rm(config, { recursive: true, force: true })
        }
    },
)
