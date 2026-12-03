import { readdir, readFile, mkdir, writeFile } from 'node:fs/promises'
import { zipSync } from 'fflate'
await mkdir('packages', { recursive: true })
for (const family of ['chrome', 'edge', 'firefox', 'safari']) {
    const root = 'dist/' + family
    const entries = {}
    for (const file of (await readdir(root, { recursive: true })).sort()) {
        if (/\.(?:js|css|html|json|txt)$/.test(file))
            entries[file.replaceAll('\\', '/')] = await readFile(root + '/' + file)
    }
    await writeFile('packages/passvault-' + family + '.zip', zipSync(entries))
}
