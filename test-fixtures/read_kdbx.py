"""Independent, deliberately narrow reader for the committed KDBX profiles."""
import base64
import ctypes
import ctypes.util
import gzip
import hashlib
import hmac
import io
import xml.etree.ElementTree as ET

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.padding import PKCS7


def check(value, message):
    if not value:
        raise ValueError(message)


class Reader(io.BytesIO):
    def take(self,n):
        data = self.read(n)
        check(len(data)==n,'truncated')
        return data

    def number(self,n):
        return int.from_bytes(self.take(n),'little')

    def fields(self,width):
        fields = {}
        while True:
            key = self.number(1)
            val = self.take(self.number(width))
            if key == 0:
                return fields
            check(key not in fields,'duplicate field')
            fields[key] = val


def digest(data):
    return hashlib.sha256(data).digest()


def salsa_decrypt(key, data):
    lib = ctypes.CDLL(ctypes.util.find_library('gcrypt'))
    lib.gcry_check_version(None)
    cipher = ctypes.c_void_p()
    algo = lib.gcry_cipher_map_name(b'SALSA20')
    check(algo and lib.gcry_cipher_open(ctypes.byref(cipher),algo,4,0)==0,'Salsa20')
    try:
        check(lib.gcry_cipher_setkey(cipher,key,len(key))==0,'Salsa20 key')
        check(lib.gcry_cipher_setiv(cipher,bytes.fromhex('e830094b97205d2a'),8)==0,'Salsa20 nonce')
        result = ctypes.create_string_buffer(len(data))
        check(lib.gcry_cipher_decrypt(cipher,result,len(data),data,len(data))==0,'Salsa20 decrypt')
        return result.raw
    finally:
        lib.gcry_cipher_close(cipher)


def decrypt(blob,password):
    source = Reader(blob)
    check(source.take(8)==bytes.fromhex('03d9a29a67fb4bb5'),'magic')
    ver = source.number(4)
    check(ver in (0x30001,0x40000),'version')
    old = ver == 0x30001
    f = source.fields(2 if old else 4)
    header = blob[:source.tell()]
    check(f[2].hex()=='31c1f2e6bf714350be5805216afc5aff' and f[3]==bytes([1,0,0,0]),'profile')
    if old:
        salt, rounds = f[5],int.from_bytes(f[6],'little')
    else:
        params = Reader(f[11])
        check(params.number(2)==256,'KDF version')
        vals = {}
        while kind := params.number(1):
            name = params.take(params.number(4))
            vals[name] = (kind,params.take(params.number(4)))
        check(vals[b'$UUID']==(66,bytes.fromhex('c9d9f39a628a4460bf740d08c18a4fea')),'KDF')
        check(not params.read() and vals[b'S'][0]==66 and vals[b'R'][0]==5,'KDF params')
        salt, rounds = vals[b'S'][1],int.from_bytes(vals[b'R'][1],'little')
    check(rounds<=10000,'work limit')
    aes = Cipher(algorithms.AES(salt),modes.ECB()).encryptor()
    state = digest(digest(password.encode()))
    for _ in range(rounds):
        state = aes.update(state)
    material = f[4]+digest(state)
    if old:
        ciphertext = source.read()
    else:
        check(source.take(32)==digest(header),'header checksum')
        base = hashlib.sha512(material+b'\x01').digest()

        def authenticate(idx,message,tag):
            key = hashlib.sha512(idx.to_bytes(8,'little') + base).digest()
            check(hmac.compare_digest(hmac.digest(key,message,'sha256'),tag),'HMAC')
        authenticate(2**64-1,header,source.take(32))
        ciphertext = bytearray()
        i = 0
        while True:
            tag, size = source.take(32),source.take(4)
            data = source.take(int.from_bytes(size,'little'))
            authenticate(i,i.to_bytes(8,'little')+size+data,tag)
            if not data:
                break
            ciphertext.extend(data)
            i += 1
        check(not source.read(),'trailing blocks')
    dec = Cipher(algorithms.AES(digest(material)),modes.CBC(f[7])).decryptor()
    unpad = PKCS7(128).unpadder()
    plain = unpad.update(dec.update(ciphertext)+dec.finalize()) + unpad.finalize()
    if old:
        blocks = Reader(plain)
        check(blocks.take(32)==f[9] and blocks.number(4)==0,'start block')
        checksum = blocks.take(32)
        data = blocks.take(blocks.number(4))
        check(digest(data)==checksum and blocks.number(4)==1 and blocks.read()==bytes(36),'hashed blocks')
        doc = ET.fromstring(gzip.decompress(data))
        check(base64.b64decode(doc.findtext('Meta/HeaderHash'))==digest(header),'header hash')
        check(int.from_bytes(f[10],'little')==2,'inner cipher')
        unwrap = lambda data: salsa_decrypt(digest(f[8]),data)
    else:
        unpacked = Reader(gzip.decompress(plain))
        inner = unpacked.fields(4)
        check(int.from_bytes(inner[1],'little')==3,'inner cipher')
        kh = hashlib.sha512(inner[2]).digest()
        unwrap = Cipher(algorithms.ChaCha20(kh[:32],bytes(4)+kh[32:44]),mode=None).decryptor().update
        doc = ET.fromstring(unpacked.read())
    node = doc.find(".//String[Key='Password']/Value")
    check(node.attrib.pop('Protected')=='True','protected password')
    node.text = unwrap(base64.b64decode(node.text,validate=True)).decode()
    return doc
