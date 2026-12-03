"""Deterministic KDBX writer. All keys and low work factors are for fixtures only."""
import base64
import ctypes
import ctypes.util
import gzip
import hashlib
import hmac
import struct
import xml.etree.ElementTree as ET

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.padding import PKCS7


def u32(i):
    return struct.pack('<I', i)


def u64(i):
    return struct.pack('<Q', i)


def sha(b):
    return hashlib.sha256(b).digest()


def seed(label):
    return sha(('pv_fixture_' + label).encode())


def transform(password, salt, rounds):
    value = sha(sha(password.encode()))
    aes = Cipher(algorithms.AES(salt), modes.ECB()).encryptor()
    for _ in range(rounds):
        value = aes.update(value)
    return sha(value)


def inner(data, key, version):
    sodium = ctypes.CDLL(ctypes.util.find_library('sodium'))
    out = ctypes.create_string_buffer(len(data))
    if version == 3:
        func = sodium.crypto_stream_salsa20_xor
        nonce = bytes.fromhex('e830094b97205d2a')
        key = sha(key)
    else:
        func = sodium.crypto_stream_chacha20_ietf_xor
        digest = hashlib.sha512(key).digest()
        key, nonce = digest[:32], digest[32:44]
    if func(out, data, ctypes.c_ulonglong(len(data)), nonce, key):
        raise ValueError('stream cipher failure')
    return out.raw


def tag(key, index, message):
    block_key = hashlib.sha512(u64(index) + key).digest()
    return hmac.digest(block_key, message, 'sha256')


def container(xml, version):
    def field(i, value):
        size = struct.pack('<H' if version == 3 else '<I', len(value))
        return bytes([i]) + size + value

    aes_id = bytes.fromhex('31c1f2e6bf714350be5805216afc5aff')
    master, salt, stream = [seed(str(version) + x) for x in ('master','salt','inner')]
    iv = seed(str(version) + 'iv')[:16]
    rounds = 1234
    header = bytes.fromhex('03d9a29a67fb4bb5') + u32(0x30001 if version == 3 else 0x40000)
    header += field(2, aes_id) + field(3, u32(1)) + field(4, master) + field(7, iv)
    start = seed('start')
    if version == 3:
        header += field(5,salt) + field(6,u64(rounds)) + field(8,stream) + field(9,start) + field(10,u32(2))
    else:
        params = bytearray(b'\x00\x01')
        for kind, name, value in [(0x42,b'$UUID',bytes.fromhex('c9d9f39a628a4460bf740d08c18a4fea')),
                                  (0x42,b'S',salt),(5,b'R',u64(rounds))]:
            params.extend(bytes([kind]) + u32(len(name)) + name + u32(len(value)) + value)
        header += field(11,bytes(params) + b'\x00')
    header += field(0,b'\r\n\r\n')
    doc = ET.fromstring(xml)
    if version == 3:
        ET.SubElement(doc.find('Meta'),'HeaderHash').text = base64.b64encode(sha(header)).decode()
    value = doc.find(".//String[Key='Password']/Value")
    value.set('Protected','True')
    value.text = base64.b64encode(inner(value.text.encode(),stream,version)).decode()
    payload = ET.tostring(doc,encoding='utf-8')
    if version == 4:
        payload = field(1,u32(3)) + field(2,stream) + field(0,b'') + payload
    payload = gzip.compress(payload,mtime=0)
    if version == 3:
        payload = start + u32(0) + sha(payload) + u32(len(payload)) + payload + u32(1) + bytes(36)
    transformed = transform('passvault-fixture-kdbx' + str(version),salt,rounds)
    key = sha(master + transformed)
    pad = PKCS7(128).padder()
    enc = Cipher(algorithms.AES(key),modes.CBC(iv)).encryptor()
    ciphertext = enc.update(pad.update(payload) + pad.finalize()) + enc.finalize()
    if version == 3:
        return header + ciphertext
    key = hashlib.sha512(master + transformed + b'\x01').digest()
    result = header + sha(header) + tag(key,2**64-1,header)
    for i, chunk in enumerate([ciphertext,b'']):
        length = u32(len(chunk))
        result += tag(key,i,u64(i) + length + chunk) + length + chunk
    return result
