import { endianness } from 'node:os';
const little = endianness() === 'LE';
const limit = 64 * 1024;
export class FrameError extends Error {}

export function frame(payload) {
    const bytes = Buffer.from(payload);
    const prefix = Buffer.alloc(4);
    new DataView(prefix.buffer, prefix.byteOffset).setUint32(0, bytes.length, little);
    return Buffer.concat([prefix, bytes]);
}

function validate(bytes) {
    let json;
    try {
        json = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes);
        const parsed = JSON.parse(json);
        if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') throw Error();
    } catch {
        throw new FrameError('invalid_json');
    }
    // Syntax is validated above. Match complete string tokens so delimiters in
    // escaped text cannot affect nesting. Compare decoded keys (including escapes).
    const keys = new Set();
    let depth = 0;
    for (const match of json.matchAll(/"(?:\\[\s\S]|[^"\\])*"(\s*:)?|[[{\]}]/g)) {
        const token = match[0];
        if (token.startsWith('"')) {
            if (depth === 1 && match[1]) {
                const key = JSON.parse(token.slice(0, -match[1].length));
                if (keys.has(key)) throw new FrameError('duplicate_key');
                keys.add(key);
            }
        } else depth += token === '{' || token === '[' ? 1 : -1;
    }
}

export async function pump(input, output, deadline) {
    const header = Buffer.alloc(4);
    let packet;
    let used = 0;
    try {
        for await (const chunk of input) {
            let index = 0;
            while (index < chunk.length) {
                if (!packet && used === 0) deadline.start();
                const target = packet ?? header;
                const count = chunk.copy(target, used, index, index + target.length - used);
                index += count;
                used += count;
                if (used !== target.length) continue;
                if (!packet) {
                    const size = new DataView(header.buffer, header.byteOffset).getUint32(0, little);
                    if (!size || size > limit) throw new FrameError('invalid_length');
                    packet = Buffer.allocUnsafe(4 + size);
                    header.copy(packet);
                } else {
                    validate(packet.subarray(4));
                    await new Promise((ok, fail) => output.write(packet, err => err ? fail(err) : ok()));
                    deadline.stop();
                    packet = undefined;
                    used = 0;
                }
            }
        }
        if (used) throw new FrameError('truncated_frame');
    } finally {
        deadline.stop();
    }
}
