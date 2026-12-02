export type Field = 'username' | 'password' | 'newPassword' | 'totp'
export function visible(el: HTMLInputElement) {
    if (
        !el.isConnected ||
        el.disabled ||
        el.readOnly ||
        el.closest('[inert],[hidden]') ||
        el.matches(':disabled')
    )
        return false
    for (let node: Element | null = el; node; node = node.parentElement) {
        const style = el.ownerDocument.defaultView!.getComputedStyle(node)
        if (
            style.visibility !== 'visible' ||
            style.display === 'none' ||
            Number.parseFloat(style.opacity) === 0
        )
            return false
    }
    const rect = el.getBoundingClientRect()
    const view = el.ownerDocument.defaultView!
    const left = Math.max(rect.left, 0),
        top = Math.max(rect.top, 0)
    const right = Math.min(rect.right, view.innerWidth),
        bottom = Math.min(rect.bottom, view.innerHeight)
    if (right <= left || bottom <= top) return false
    return el.ownerDocument.elementFromPoint((left + right) / 2, (top + bottom) / 2) === el
}
export function detect(form: HTMLFormElement) {
    const fields: Partial<Record<Field, HTMLInputElement>> = {}
    for (const el of form.querySelectorAll('input')) {
        if (el.form !== form || !visible(el)) continue
        const tokens = el.autocomplete.split(/\s+/)
        let field: Field | undefined
        if (el.type === 'password') field = tokens.includes('new-password') ? 'newPassword' : 'password'
        else if (['text', 'email', 'tel', 'number'].includes(el.type) && tokens.includes('one-time-code'))
            field = 'totp'
        else if (
            ['email', 'text'].includes(el.type) &&
            (tokens.includes('username') || el.type === 'email' || /user|login|email/i.test(el.name))
        )
            field = 'username'
        if (field && !fields[field]) fields[field] = el
    }
    const kind = fields.newPassword
        ? fields.password
            ? 'change'
            : 'signup'
        : fields.password
          ? 'login'
          : fields.totp
            ? 'otp'
            : null
    return { kind, fields }
}
