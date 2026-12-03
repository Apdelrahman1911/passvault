import { test } from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'
import { detect } from '../src/core/formDetector.ts'
import { submission, fill } from '../src/core/autofillEngine.ts'
const origin = 'https://example.com'
function fixture(html) {
    const dom = new JSDOM('<form>' + html + '</form>', { url: origin })
    const w = dom.window
    const inputs = [...w.document.querySelectorAll('input')]
    inputs.forEach((input, index) => {
        input.getBoundingClientRect = () => ({
            width: 100,
            height: 20,
            bottom: index * 20 + 20,
            right: 100,
            top: index * 20,
            left: 0,
        })
    })
    w.document.elementFromPoint = (_x, y) => inputs[Math.floor(y / 20)]
    return w.document.forms[0]
}
for (const [kind, html] of Object.entries({
    login: '<input type=password>',
    signup: '<input type=password autocomplete=new-password>',
    change: '<input type=password><input type=password autocomplete=new-password>',
    otp: '<input autocomplete=one-time-code>',
})) {
    test('detect ' + kind, () => assert.equal(detect(fixture(html)).kind, kind))
}
test('fill rechecks form after each input event and enforces selection', () => {
    const f = fixture('<input name=username><input type=password>')
    const w = f.ownerDocument.defaultView
    f.elements[0].addEventListener('input', () => {
        f.action = 'https://other.example'
    })
    fill(f, origin, { username: 'test', password: 'secret' }, ['username', 'password'])
    assert.equal(f.elements[0].value, 'test')
    assert.equal(f.elements[1].value, '')
})
test('hidden and disabled inputs excluded, change saves new password', () => {
    const f = fixture(
        '<input type=password value=old><input type=password autocomplete=new-password value=fresh><input hidden name=username><input disabled autocomplete=one-time-code>',
    )
    assert.deepEqual(Object.keys(detect(f).fields), ['password', 'newPassword'])
    assert.deepEqual(submission(f, origin), { intent: 'update', password: 'fresh', username: '' })
    f.action = 'https://elsewhere.com'
    assert.equal(submission(f, origin), undefined)
})
test('covered fields and replacement password fields are never filled', () => {
    const form = fixture('<input name=username><input type=password>')
    form.ownerDocument.elementFromPoint = () => form.elements[0]
    fill(form, origin, { password: 'private' }, ['password'])
    assert.equal(form.elements[1].value, '')
})
