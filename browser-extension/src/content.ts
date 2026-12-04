import browser from 'webextension-polyfill'
import { authorizedForm, fill, submission } from './core/autofillEngine.ts'
import { detect } from './core/formDetector.ts'
import { canonicalOrigin } from './core/originMatcher.ts'
const origin = canonicalOrigin(location.href)
const documentToken = crypto.randomUUID()
let selected: HTMLFormElement | null = null
const formTokens = new WeakMap<HTMLFormElement, string>()
let approvedForm: HTMLFormElement | null = null
let approvedFields: ReturnType<typeof detect>['fields'] = {}
let banner: HTMLElement | undefined
let lang: 'ar' | 'en' = navigator.language.startsWith('ar') ? 'ar' : 'en'
const labels = {
    en: { fill: 'Fill with PassVault', save: 'Save or update in PassVault' },
    ar: { fill: 'التعبئة باستخدام PassVault', save: 'الحفظ أو التحديث في PassVault' },
}
function notice(label: keyof typeof labels.en, act: () => void) {
    banner?.remove()
    banner = document.createElement('div')
    const shadow = banner.attachShadow({ mode: 'closed' })
    const button = document.createElement('button')
    button.lang = lang
    button.dir = lang === 'ar' ? 'rtl' : 'ltr'
    button.textContent = labels[lang][label]
    button.addEventListener('click', (event) => {
        if (event.isTrusted) act()
    })
    shadow.append(button)
    document.documentElement.append(banner)
}
if (origin && window === window.top) {
    const setLanguage = (value: unknown) => {
        const next =
            value === 'ar' || value === 'en' ? value : navigator.language.startsWith('ar') ? 'ar' : 'en'
        if (lang !== next) banner?.remove()
        lang = next
    }
    void browser.storage.local.get('lang').then(
        (prefs) => setLanguage(prefs.lang),
        () => {},
    )
    browser.storage.onChanged.addListener((changes, area) => {
        if (area === 'local' && changes.lang) setLanguage(changes.lang.newValue)
    })
    document.addEventListener('focusin', async (event) => {
        const form = event.target instanceof HTMLInputElement && event.target.form
        if (!form || !authorizedForm(form, origin) || !detect(form).kind) return
        selected = form
        if (await browser.runtime.sendMessage({ type: 'inline' }))
            notice('fill', () => {
                void browser.runtime.sendMessage({ type: 'show' })
            })
    })
    function offerSave(form: HTMLFormElement) {
        notice('save', () => {
            const value = submission(form, origin!)
            if (value) void browser.runtime.sendMessage({ type: 'save', documentToken, value })
            banner?.remove()
        })
    }
    document.addEventListener('change', (event) => {
        const input = event.target
        if (
            event.isTrusted &&
            input instanceof HTMLInputElement &&
            input.type === 'password' &&
            input.form &&
            authorizedForm(input.form, origin)
        )
            offerSave(input.form)
    })
    document.addEventListener(
        'submit',
        (event) => {
            const form = event.target
            if (
                !event.isTrusted ||
                !(form instanceof HTMLFormElement) ||
                !authorizedForm(form, origin) ||
                !detect(form).kind
            )
                return
            offerSave(form)
        },
        true,
    )
    browser.runtime.onMessage.addListener((msg: any, sender: browser.Runtime.MessageSender) => {
        if (sender.id !== browser.runtime.id) return
        if (msg.type === 'clear') {
            selected = null
            approvedForm = null
            approvedFields = {}
            banner?.remove()
            return
        }
        const forms = [...document.forms].filter((f) => authorizedForm(f, origin) && detect(f).kind)
        const form = selected && forms.includes(selected) ? selected : forms.length === 1 ? forms[0] : null
        if (form && !formTokens.has(form)) formTokens.set(form, crypto.randomUUID())
        const formToken = form && formTokens.get(form)
        if (msg.type === 'probe')
            return Promise.resolve({
                documentToken,
                formToken,
                fields: form ? Object.keys(detect(form).fields) : [],
            })
        if (
            msg.type === 'fill' &&
            msg.documentToken === documentToken &&
            msg.origin === origin &&
            form &&
            formToken === msg.formToken &&
            form === approvedForm
        ) {
            approvedForm = null
            const current = detect(form).fields
            if (!msg.fields.every((name: keyof typeof current) => current[name] === approvedFields[name]))
                return Promise.resolve(false)
            approvedFields = {}
            fill(form, origin, msg.values, msg.fields)
            return Promise.resolve(true)
        }
        if (
            msg.type === 'select' &&
            form &&
            msg.formToken === formToken &&
            msg.documentToken === documentToken
        ) {
            approvedForm = form
            approvedFields = detect(form).fields
            return Promise.resolve(true)
        }
    })
}
