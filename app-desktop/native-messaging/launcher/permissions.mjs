import fs from 'node:fs';
import path from 'node:path';

// A private leaf can still be replaced through a writable ancestor. A trusted
// sticky directory such as /tmp protects its child when that child is owned.
export function protectedAncestors(file) {
    let child = path.resolve(file);
    for (;;) {
        const parent = path.dirname(child);
        if (parent === child) return true;
        const stat = fs.lstatSync(parent);
        if (!stat.isDirectory() || ![0, process.getuid()].includes(stat.uid)) return false;
        if ((stat.mode & 0o022) && !(stat.mode & 0o1000)) return false;
        child = parent;
    }
}
