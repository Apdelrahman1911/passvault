// Browser-managed non-exportable wrapping key and ciphertext live in extension-private IndexedDB.
import { generateIdentity, identityFromSeed } from './nativeProtocol.ts'
function result<T>(request: IDBRequest<T>): Promise<T> {
    return new Promise((resolve, reject) => {
        request.onsuccess = () => resolve(request.result)
        request.onerror = () => reject(request.error)
    })
}
export async function loadIdentity() {
    const open = indexedDB.open('passvault.identity', 1)
    open.onupgradeneeded = () => open.result.createObjectStore('identity')
    const db = await result(open)
    try {
        const saved = await result(db.transaction('identity').objectStore('identity').get('static'))
        if (saved) {
            const seed = new Uint8Array(
                await crypto.subtle.decrypt({ name: 'AES-GCM', iv: saved.iv }, saved.key, saved.box),
            )
            // The keypair takes ownership of its input.
            const privateKey = seed.slice()
            try {
                return identityFromSeed(privateKey)
            } catch (error) {
                privateKey.fill(0)
                throw error
            } finally {
                seed.fill(0)
            }
        }
        const identity = generateIdentity()
        try {
            const key = await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, [
                'encrypt',
                'decrypt',
            ])
            const iv = crypto.getRandomValues(new Uint8Array(12))
            const seed = new Uint8Array(identity.privateKey)
            const box = await crypto.subtle
                .encrypt({ name: 'AES-GCM', iv }, key, seed)
                .finally(() => seed.fill(0))
            const tx = db.transaction('identity', 'readwrite')
            tx.objectStore('identity').add({ key, iv, box }, 'static')
            await new Promise<void>((ok, fail) => {
                tx.oncomplete = () => ok()
                tx.onabort = () => fail(tx.error)
            })
            return identity
        } catch (err) {
            identity.privateKey.fill(0)
            throw err
        }
    } finally {
        db.close()
    }
}
