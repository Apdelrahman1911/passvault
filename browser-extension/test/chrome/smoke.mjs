import assert from 'node:assert/strict'
import { mkdtemp, writeFile, mkdir, rm, access, cp, chmod, readFile } from 'node:fs/promises'
import path from 'node:path'
import net from 'node:net'
import { once } from 'node:events'
import { serve } from './broker.mjs'
import { chromium } from 'playwright-core'
const root = path.resolve('.')
const temp = await mkdtemp(path.join(root, '.chrome-test-'))
let server
let chrome
try {
    const config = path.join(temp, 'config')
    const marker = path.join(temp, 'pending')
    const executablePath = process.env.CHROME_BIN || '/usr/bin/google-chrome'
    chrome = await chromium.launchPersistentContext(path.join(temp, 'profile'), {
        executablePath,
        headless: true,
        env: {
            ...process.env,
            PASSVAULT_SOCKET_DIR: temp,
            XDG_CONFIG_HOME: config,
            XDG_CACHE_HOME: path.join(temp, 'cache'),
        },
        ignoreDefaultArgs: ['--disable-extensions'],
        args: ['--enable-unsafe-extension-debugging'],
    })
    const cdp = await chrome.browser().newBrowserCDPSession()
    const { id } = await cdp.send('Extensions.loadUnpacked', { path: path.join(root, 'dist/chrome') })
    const nativeDir = path.join(temp, 'profile', 'NativeMessagingHosts')
    await mkdir(nativeDir, { recursive: true })
    const staging = path.join(temp, 'native-messaging')
    await cp(path.resolve('../app-desktop/native-messaging'), staging, { recursive: true })
    const profiles = path.join(staging, 'manifests', 'profiles.json')
    const configIds = JSON.parse(await readFile(profiles, 'utf8'))
    configIds.development.chrome = id
    await writeFile(profiles, JSON.stringify(configIds))
    const host = path.join(staging, 'launcher', 'passvault-native-host')
    const socketPath = path.join(temp, 'broker.sock')
    server = net.createServer((socket) => {
        serve(socket, id, marker).catch(() => socket.destroy())
    })
    server.listen(socketPath)
    await once(server, 'listening')
    await chmod(socketPath, 0o600)
    await writeFile(
        path.join(nativeDir, 'com.passvault.native_messaging.json'),
        JSON.stringify({
            type: 'stdio',
            name: 'com.passvault.native_messaging',
            description: 'Test',
            path: host,
            allowed_origins: ['chrome-extension://' + id + '/'],
        }),
    )
    const page = await chrome.newPage()
    await page.route('**/*', (r) =>
        r.fulfill({
            status: 200,
            contentType: 'text/html',
            body: '<form><input name=username><input type=password></form>',
        }),
    )
    await page.goto('https://vault.example.org')
    const popup = await chrome.newPage()
    await popup.goto('chrome-extension://' + id + '/popup/index.html')
    await page.bringToFront()
    await popup.waitForFunction(() => document.querySelector('#status').textContent === 'Locked', undefined, {
        polling: 100,
        timeout: 10000,
    })
    await popup.evaluate(() => document.querySelector('#connect').click())
    await popup.waitForFunction(
        () => document.querySelector('#words').textContent.split(' ').length === 6,
        undefined,
        { timeout: 8000, polling: 100 },
    )
    await popup.evaluate(() => document.querySelector('#approve').click())
    await popup.waitForFunction(() => !!document.querySelector('#items button'), undefined, {
        timeout: 8000,
        polling: 100,
    })
    await popup.evaluate(() => {
        document.querySelector('#items button').click()
        document.querySelector('#fill').click()
    })
    await page.waitForFunction(
        () => document.querySelector('[type=password]').value === 'fixture-only',
        undefined,
        { timeout: 5000 },
    )
    assert.equal(await page.$eval('[name=username]', (e) => e.value), 'alice')
    await page.$eval('[type=password]', (e) => {
        e.value = ''
    })
    async function choose(title) {
        await popup.waitForFunction(() => !!document.querySelector('#items button'), undefined, {
            polling: 100,
            timeout: 10000,
        })
        await popup.evaluate((title) => {
            const button = [...document.querySelectorAll('#items button')].find(
                (b) => b.textContent === title,
            )
            button.click()
            document.querySelector('#fill').click()
        }, title)
    }
    await choose('Deny')
    await popup.waitForFunction(
        () => document.querySelector('#status').textContent.includes('denied'),
        undefined,
        { polling: 100, timeout: 10000 },
    )
    assert.equal(await page.$eval('[type=password]', (e) => e.value), '')
    await choose('Hold')
    for (let i = 0; i < 50; i++) {
        try {
            await access(marker)
            break
        } catch {
            await new Promise((ok) => setTimeout(ok, 100))
        }
    }
    await access(marker)
    await page.goto('https://other.example.org')
    await popup.waitForFunction(() => document.querySelector('#status').textContent === 'Locked', undefined, {
        polling: 100,
        timeout: 10000,
    })
    assert.equal(await page.$eval('[type=password]', (e) => e.value), '')
    const persisted = await popup.evaluate(() => chrome.storage.local.get(null))
    assert.ok(persisted.peerPin)
    assert.deepEqual(Object.keys(persisted).sort(), ['pairAttempts', 'peerPin'])
    await popup.evaluate(() => document.querySelector('#connect').click())
    await popup.waitForFunction(
        () => document.querySelector('#status').textContent === 'Unlocked',
        undefined,
        { polling: 100, timeout: 10000 },
    )
    await popup.evaluate(() => document.querySelector('#lock').click())
    await popup.waitForFunction(() => document.querySelector('#status').textContent === 'Locked', undefined, {
        polling: 100,
        timeout: 10000,
    })
    console.log(
        'PASS Chrome unpacked extension, native stdio XX pairing, candidate selection, approved fill, denied fill, navigation during release, pinned reconnect and lock',
    )
} finally {
    await chrome?.close()
    server?.close()
    await rm(temp, { recursive: true, force: true })
}
