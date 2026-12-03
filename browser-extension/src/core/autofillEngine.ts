import { detect, type Field } from './formDetector.ts'
import { matchesOrigin } from './originMatcher.ts'
export function authorizedForm(form: HTMLFormElement, origin: string) {
    const view = form.ownerDocument.defaultView
    if (
        !view ||
        view !== view.top ||
        !form.isConnected ||
        !matchesOrigin(origin, view.location.href, form.action)
    )
        return false
    return [...form.elements].every(
        (el) =>
            !el.hasAttribute('formaction') ||
            matchesOrigin(origin, origin, (el as HTMLButtonElement).formAction),
    )
}
export function fill(
    form: HTMLFormElement,
    origin: string,
    values: Partial<Record<Field, string>>,
    approved: Field[],
) {
    const initial = detect(form).fields
    for (const name of approved) {
        if (!authorizedForm(form, origin)) break
        const input = detect(form).fields[name]
        const value = values[name]
        if (!input || input !== initial[name] || typeof value !== 'string') continue
        input.value = value
        input.dispatchEvent(new input.ownerDocument.defaultView!.Event('input', { bubbles: true }))
        input.dispatchEvent(new input.ownerDocument.defaultView!.Event('change', { bubbles: true }))
    }
}
export function submission(form: HTMLFormElement, origin: string) {
    if (!authorizedForm(form, origin)) return
    const { kind, fields } = detect(form)
    const password = (fields.newPassword || fields.password)?.value
    if (kind && password)
        return {
            intent: kind === 'change' ? 'update' : 'save',
            username: fields.username?.value ?? '',
            password,
        }
}
