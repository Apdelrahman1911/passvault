import { build } from 'esbuild'
import { mkdir, copyFile, rm, readdir, readFile, writeFile } from 'node:fs/promises'
for (const family of ['chrome', 'edge', 'firefox', 'safari']) {
    const dir = 'dist/' + family
    await rm(dir, { recursive: true, force: true })
    await mkdir(dir + '/popup', { recursive: true })
    const result = await build({
        metafile: true,
        entryPoints: ['src/background.ts', 'src/content.ts', 'src/popup/popup.ts'],
        outbase: 'src',
        outdir: dir,
        bundle: true,
        target: 'es2022',
        define: { FAMILY: JSON.stringify(family) },
        legalComments: 'eof',
    })
    const packages = new Set(
        Object.keys(result.metafile.inputs)
            .map((file) => file.match(/^node_modules\/((?:@[^/]+\/)?[^/]+)/)?.[1])
            .filter(Boolean),
    )
    const notices = [await readFile('vendor/noise/LICENSE-MIT', 'utf8')]
    for (const pkg of [...packages].sort()) {
        const directory = 'node_modules/' + pkg
        const filenames = (await readdir(directory)).filter((f) => /^(license|notice|copying)/i.test(f))
        const paths = filenames.length
            ? filenames.map((f) => directory + '/' + f)
            : ['vendor/licenses/' + pkg + '.txt']
        notices.push(pkg, ...(await Promise.all(paths.map((f) => readFile(f, 'utf8')))))
    }
    await writeFile(dir + '/THIRD_PARTY_NOTICES.txt', notices.join('\n\n'))
    for (const name of ['index.html', 'styles.css'])
        await copyFile('src/popup/' + name, dir + '/popup/' + name)
    await copyFile('manifests/' + family + '.manifest.json', dir + '/manifest.json')
}
