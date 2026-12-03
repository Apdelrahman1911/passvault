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
        {
            timeout: 8000,
            polling: 100,
        },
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
        {
            timeout: 5000,
        },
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
    const waitFor = (selector, text) =>
        popup.waitForFunction(
            ([selector, text]) => document.querySelector(selector)?.textContent.includes(text),
            [selector, text],
            { polling: 100, timeout: 8000 },
        )
    await waitFor('#status', 'Filled')
    await popup.locator('#items').getByRole('button', { name: 'Example', exact: true }).click()
    await popup.locator('#otp').click()
    await waitFor('#status', 'Code displayed')
    await waitFor('#otpValue', '123456')
    assert.equal(await popup.locator('#title').textContent(), 'Example')
    await popup.locator('#copy').click()
    await waitFor('#status', 'Password copied')
    await popup.locator('#fill').click()
    await waitFor('#status', 'Filled')
    await page.$eval('[type=password]', (e) => {
        e.value = ''
    })

    await popup.locator('#passkeys').click()
    await waitFor('#passkeyItems', 'Fixture passkey')
    // Read the broker-backed copy receipt from the actual extension message handler.
    const copied = await popup.evaluate(async () => {
        const result = await chrome.runtime.sendMessage({ type: 'list' })
        return chrome.runtime.sendMessage({
            type: 'release',
            action: 'copy',
            fields: ['password'],
            context: result.context,
            vault: result.vault,
            handle: result.items[0].handle,
        })
    })
    assert.deepEqual(copied, { copied: true, clearAfterSeconds: 15 })

    await popup.locator('#next').click()
    await waitFor('#items', 'Extra 22')
    await popup.locator('#previous').click()
    await waitFor('#items', 'Example')
    await popup.locator('#search').fill('Extra 22')
    await waitFor('#items', 'Extra 22')
    assert.equal(await popup.locator('#items button').count(), 1)
    await popup.locator('#search').fill('')
    await popup.locator('#switch').selectOption('second')
    await waitFor('#items', 'Second login')
    await popup.locator('#items').getByRole('button', { name: 'Second login' }).click()
    assert.ok(await popup.locator('#copy').isDisabled())
    assert.ok(await popup.locator('#copyUnavailable').isVisible())
    await popup.locator('#switch').selectOption('test')
    await waitFor('#items', 'Example')

    await popup.setViewportSize({ width: 320, height: 720 })
    for (const [lang, theme] of [
        ['en', 'light'],
        ['ar', 'dark'],
    ]) {
        if (lang === 'ar') await popup.locator('#lang').click()
        await popup.evaluate((theme) => {
            document.documentElement.dataset.theme = theme
        }, theme)
        const measurements = await popup.evaluate(() => {
            const input = document.querySelector('#search')
            const rgb = (value) => value.match(/\d+/g).map(Number)
            const light = (value) =>
                rgb(value)
                    .map((n) => {
                        const channel = n / 255
                        return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4
                    })
                    .reduce((total, channel, i) => total + channel * [0.2126, 0.7152, 0.0722][i], 0)
            const hint = light(getComputedStyle(input, '::placeholder').color)
            const bg = light(getComputedStyle(input).backgroundColor)
            return {
                width: document.documentElement.scrollWidth,
                button: document.querySelector('#refresh').getBoundingClientRect().height,
                contrast: (Math.max(hint, bg) + 0.05) / (Math.min(hint, bg) + 0.05),
                lang: document.documentElement.lang,
                toggle: document.querySelector('#lang').lang,
                label: input.labels[0].textContent,
            }
        })
        assert.equal(measurements.width, 320)
        assert.ok(measurements.button >= 44)
        assert.ok(measurements.contrast >= 4.5)
        assert.equal(measurements.lang, lang)
        assert.equal(measurements.toggle, lang === 'ar' ? 'en' : 'ar')
        assert.ok(measurements.label)
    }
    await popup.locator('#items').getByRole('button', { name: 'Example', exact: true }).click()
    await popup.locator('#otp').click()
    await waitFor('#otpTime', 'ث')
    await popup.locator('#lang').click()
    await waitFor('#otpTime', 's')
    await popup.evaluate(() => chrome.storage.local.remove('lang'))

    await choose('Deny')
    await popup.waitForFunction(
        () => document.querySelector('#status').textContent.includes('denied'),
        undefined,
        {
            polling: 100,
            timeout: 10000,
        },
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
        {
            polling: 100,
            timeout: 10000,
        },
    )
    await popup.evaluate(() => document.querySelector('#lock').click())
    await popup.waitForFunction(() => document.querySelector('#status').textContent === 'Locked', undefined, {
        polling: 100,
        timeout: 10000,
    })
    console.log(
        'PASS Chrome unpacked extension, native pairing, brokered copy, OTP selection retention, passkey listing, paginated search, vault selection, EN/AR layout and contrast, fill, navigation, reconnect and lock',
    )
} finally {
    await chrome?.close()
    server?.close()
    await rm(temp, { recursive: true, force: true })
}
