import assert from 'node:assert/strict'
import { access, readFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import path from 'node:path'

const root = process.cwd()
const { chromium } = createRequire(path.join(root, 'package.json'))('playwright-core')
const browser = await chromium.launch({
    executablePath: process.env.CHROME_BIN ?? '/usr/bin/google-chrome',
    headless: true,
})
try {
    for (const family of ['edge', 'firefox']) {
        const bundle = path.join(root, 'dist', family)
        const manifest = JSON.parse(await readFile(path.join(bundle, 'manifest.json'), 'utf8'))
        assert.equal(manifest.manifest_version, 3)
        assert.ok(manifest.permissions.includes('nativeMessaging'))
        assert.match(manifest.content_security_policy.extension_pages, /script-src 'self'/)
        const scripts = manifest.background.scripts ?? [manifest.background.service_worker]
        await Promise.all(scripts.map((script) => access(path.join(bundle, script))))
        if (family === 'firefox') assert.ok(manifest.browser_specific_settings.gecko.id)
        else assert.equal(manifest.background.service_worker, 'background.js')

        const page = await browser.newPage({ locale: 'en-US', viewport: { width: 320, height: 650 } })
        try {
            // Exercise each packaged popup with a synthetic WebExtension API. The Chrome suite covers native messaging.
            await page.addInitScript(() => {
                let dropSelection = false
                const item = {
                    selectionId: 'selection', handle: 'one-use', title: 'Fixture login', username: 'fixture@example.invalid',
                }
                const runtime = {
                    id: 'fixture',
                    connect: () => ({ onMessage: { addListener() {} }, onDisconnect: { addListener() {} } }),
                    async sendMessage(message) {
                        if (message.type === 'state') return { phase: 'ready' }
                        if (message.type === 'list') return {
                            context: {
                                origin: 'https://fixture.example.invalid', tabId: 1,
                                documentToken: 'token', documentId: 'document', fields: ['totp', 'password'],
                            },
                            items: dropSelection ? [] : [item],
                            vault: 'test',
                            vaults: [{ id: 'test', name: 'Test vault' }],
                            capabilities: { copySecret: false, passkeys: false, candidatePaging: true },
                        }
                        if (message.type === 'release') {
                            assertRelease(message)
                            if (window.dropSelectionOnRelease) dropSelection = true
                            return { totp: '123456', expiresAt: Date.now() + 15_000 }
                        }
                        throw Error('Unexpected browser message')
                    },
                }
                function assertRelease(message) {
                    if (message.action !== 'display' || message.handle !== item.handle ||
                        message.fields.join() !== 'totp') throw Error('Wrong release request')
                }
                window.browser = { runtime, storage: { local: { get: async () => ({}), set: async () => {} } } }
                window.chrome.runtime = runtime
            })
            const origin = 'https://popup.example.invalid'
            const assets = new Map()
            for (const file of [manifest.action.default_popup, 'popup/styles.css', 'popup/popup.js']) {
                assets.set('/' + file, {
                    path: path.join(bundle, file),
                    contentType: file.endsWith('.js') ? 'application/javascript'
                        : file.endsWith('.css') ? 'text/css' : 'text/html',
                })
            }
            await page.route('**/*', (route) => {
                const url = new URL(route.request().url())
                const asset = url.origin === origin && assets.get(url.pathname)
                return asset ? route.fulfill(asset) : route.abort()
            })
            await page.goto(origin + '/' + manifest.action.default_popup)
            await page.getByRole('status').filter({ hasText: 'Unlocked' }).waitFor()
            await page.getByRole('combobox', { name: 'Vault' }).waitFor()
            const item = page.getByRole('button', { name: 'Fixture login' })
            await item.click()
            await page.getByRole('button', { name: 'Show code', exact: true }).click()
            await page.getByRole('status').filter({ hasText: 'Code displayed' }).waitFor()
            assert.equal(await page.locator('#otpValue').textContent(), '123456')
            await page.evaluate(() => { window.dropSelectionOnRelease = true })
            await page.getByRole('button', { name: 'Show code', exact: true }).click()
            await page.getByRole('status').filter({ hasText: 'no longer in these results' }).waitFor()
            assert.equal(await page.locator('#otpValue').textContent(), '')
            assert.equal(await page.locator('#detail').isVisible(), false)
            assert.equal(await page.locator('#search').evaluate((el) => document.activeElement === el), true)

            await page.getByText('Settings', { exact: true }).click()
            for (const theme of ['light', 'dark']) {
                await page.getByLabel('Theme').selectOption(theme)
                const measures = await page.locator('#search').evaluate((input) => {
                    function luminance(color) {
                        const rgb = color.match(/[\d.]+/g).slice(0, 3).map((value) => {
                            const s = Number(value) / 255
                            return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4
                        })
                        return 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]
                    }
                    const style = getComputedStyle(input)
                    const bg = luminance(style.backgroundColor)
                    const contrast = (color) => {
                        const fg = luminance(color)
                        return (Math.max(bg, fg) + 0.05) / (Math.min(bg, fg) + 0.05)
                    }
                    return {
                        text: contrast(style.color),
                        placeholder: contrast(getComputedStyle(input, '::placeholder').color),
                        height: input.getBoundingClientRect().height,
                    }
                })
                assert.ok(measures.text >= 4.5 && measures.placeholder >= 4.5)
                assert.ok(measures.height >= 44)
            }
            await page.getByRole('button', { name: 'العربية' }).click()
            assert.equal(await page.locator('html').getAttribute('lang'), 'ar')
            assert.equal(await page.locator('html').getAttribute('dir'), 'rtl')
            await page.getByRole('combobox', { name: 'الخزنة' }).waitFor()
            assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
            await page.getByRole('button', { name: 'English' }).click()
            assert.equal(await page.locator('html').getAttribute('dir'), 'ltr')
            console.log(`PASS ${family} packaged manifest and popup accessibility, contrast, RTL and OTP cleanup`)
        } finally {
            await page.close()
        }
    }
} finally {
    await browser.close()
}
