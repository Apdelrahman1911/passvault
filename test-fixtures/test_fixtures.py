import csv
import ctypes
import ctypes.util
import hashlib
import io
import ipaddress
import json
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path, PurePosixPath
from urllib.parse import urlsplit
from xml.parsers import expat

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, ed25519

from generate_and_verify import generate
from read_kdbx import decrypt

ROOT = Path(__file__).resolve().parent
INTER = ROOT / 'interchange'
EXPECTED = json.loads((INTER/'expected-canonical.json').read_bytes())


def read_csv(path):
    with path.open(encoding='utf-8-sig',newline='') as f:
        return list(csv.DictReader(f,strict=True))


def xml_item(doc):
    group = doc.find('Root/Group')
    values = {s.findtext('Key'):s.findtext('Value') for s in group.findall('Entry/String')}
    return dict(type='Login',folder=group.findtext('Name'),title=values['Title'],urls=[values['URL']],
                username=values['UserName'],password=values['Password'],notes=values['Notes'],totp=values['otp'])


class Interchange(unittest.TestCase):
    def test_reproducible_inventory(self):
        data = generate()
        actual = {str(p.relative_to(ROOT)) for d in ('interchange','passkeys','devtools')
                  for p in (ROOT/d).rglob('*') if p.is_file()}
        self.assertEqual(set(data),actual)
        for filename, body in data.items():
            with self.subTest(filename=filename):
                self.assertEqual((ROOT/filename).read_bytes(),body)
        self.assertLess(sum(len(b) for b in data.values()),500_000)

    def test_csv(self):
        for name,items in EXPECTED.items():
            if not name.endswith('.csv'):
                continue
            with self.subTest(name=name):
                result = []
                for row in read_csv(INTER/name):
                    r = {k.lower():v for k,v in row.items()}
                    if name.startswith('bitwarden'):
                        label, val = r['fields'].split(': ',1)
                        item = dict(type={'login':'Login'}[r['type']],title=r['name'],username=r['login_username'],
                            password=r['login_password'],notes=r['notes'],urls=r['login_uri'].splitlines(),totp=r['login_totp'],
                            folder=r['folder'],favorite=bool(int(r['favorite'])),reprompt=int(r['reprompt']),
                            customFields=[dict(name=label,value=val,hidden=False)])
                    else:
                        item = dict(type='Login',title=r.get('title',r.get('name')),username=r['username'],
                                    password=r['password'],urls=[r['url']],notes=r.get('notes',r.get('note')))
                        for field in ['otpauth','totp','group']:
                            if field in r:
                                item['folder' if field=='group' else 'totp'] = r[field]
                    result.append(item)
                self.assertEqual(result,items)
        raw = (INTER/'generic/items.csv').read_bytes()
        self.assertTrue(raw.startswith(b'\xef\xbb\xbf') and raw.endswith(b'\r\n'))
        self.assertIn(b'""quoted""\n',raw)

    def test_generic_json(self):
        self.assertEqual(json.loads((INTER/'generic/items.json').read_bytes())['items'],EXPECTED['generic/items.json'])

    def test_bitwarden(self):
        name = 'bitwarden/export.json'
        src = json.loads((INTER/name).read_bytes())
        self.assertIs(src['encrypted'],False)
        folders = {f['id']:f['name'] for f in src['folders']}
        result = []
        for row in src['items']:
            kind = row['type']
            out = dict(type={1:'Login',2:'SecureNote',3:'CreditCard',4:'Identity'}[kind],
                       title=row['name'],folder=folders[row['folderId']],
                       sourceItemId=row['id'],sourceFolderId=row['folderId'])
            if 'notes' in row:
                out['notes'] = row['notes']
            if kind==1:
                login = row['login']
                out.update({k:login[k] for k in ('username','password','totp')})
                out.update(urls=[v['uri'] for v in login['uris']],uriMatch=[v['match'] for v in login['uris']],
                           customFields=[dict(name=f['name'],value=f['value'],hidden=f['type']==1) for f in row['fields']])
            elif kind==2:
                self.assertEqual(row['secureNote']['type'],0)
            else:
                key = 'card' if kind==3 else 'identity'
                out[key] = row[key]
            result.append(out)
        self.assertEqual(result,EXPECTED[name])

    def test_onepassword(self):
        name = 'onepassword/export.1pux'
        with zipfile.ZipFile(INTER/name) as z:
            self.assertCountEqual(z.namelist(),['export.attributes','export.data'])
            self.assertIsNone(z.testzip())
            self.assertEqual(json.loads(z.read('export.attributes'))['version'],3)
            [account] = json.loads(z.read('export.data'))['accounts']
        [vault] = account['vaults']
        [i] = vault['items']
        overview, details = i['overview'],i['details']
        self.assertEqual(overview['url'],overview['urls'][0]['url'])
        item = dict(type={'001':'Login'}[i['categoryUuid']],title=overview['title'],urls=[v['url'] for v in overview['urls']],
                    vault=vault['attrs']['name'],notes=details['notesPlain'],totp=details['sections'][0]['fields'][0]['value']['totp'],
                    state=i['state'],favoriteIndex=i['favIndex'],createdAt=i['createdAt'],updatedAt=i['updatedAt'])
        item.update(sourceItemId=i['uuid'],sourceCategory=i['categoryUuid'],sourceVaultId=vault['attrs']['uuid'],
                    sourceAccountId=account['attrs']['uuid'],sections=details['sections'])
        item.update({f['designation']:f['value'] for f in details['loginFields']})
        self.assertEqual([item],EXPECTED[name])

    def test_xml(self):
        name = 'keepass/export.xml'
        self.assertEqual([xml_item(ET.parse(INTER/name))],EXPECTED[name])

    def test_database_decryption(self):
        for v in [3,4]:
            name = f'keepass/export-v{v}.kdbx'
            raw = (INTER/name).read_bytes()
            password = f'passvault-fixture-kdbx{v}'
            with self.subTest(version=v):
                self.assertEqual([xml_item(decrypt(raw,password))],EXPECTED[name])
                with self.assertRaises(ValueError):
                    decrypt(raw,password+'wrong')
                with self.assertRaises(ValueError):
                    decrypt(raw[:-1]+bytes([raw[-1]^1]),password)

    def test_admission(self):
        base = INTER/'adversarial'
        cells = [row['value'][0] for row in read_csv(base/'csv-formula-injection.csv')]
        self.assertEqual(cells,list('=+-@\t\r'))
        for path in base.glob('*.kdbx'):
            with self.assertRaises(ValueError):
                decrypt(path.read_bytes(),'dummy')
        parser = expat.ParserCreate()
        def reject(*_args):
            raise ValueError('DTD')
        parser.StartDoctypeDeclHandler = reject
        with self.assertRaisesRegex(ValueError,'DTD'):
            parser.Parse((base/'xml-xxe.xml').read_bytes(),True)
        path, ratio = json.loads((base/'archive-admission.json').read_bytes())
        self.assertIn('..',PurePosixPath(path['member']).parts)
        self.assertGreater(ratio['expandedBytes'],200*ratio['compressedBytes']+2**20)


class Wire(io.BytesIO):
    def take(self,n):
        raw = self.read(n)
        if len(raw)!=n:
            raise ValueError('truncated')
        return raw

    def integer(self,n):
        return int.from_bytes(self.take(n),'big')

    def string(self):
        return self.take(self.integer(4))

    def end(self):
        if self.read():
            raise ValueError('trailing data')

    def cbor(self):
        major, length = divmod(self.integer(1),32)
        if length>=24:
            length = self.integer({24:1,25:2}[length])
        if major==5:
            mapping = {}
            for _ in range(length):
                k = self.cbor()
                mapping[k] = self.cbor()
            return mapping
        if major==0:
            return length
        if major==1:
            return -1-length
        value = self.take(length)
        return value.decode() if major==3 else value


def decode(raw):
    r = Wire(raw)
    val = r.cbor()
    r.end()
    return val


def sha(data):
    return hashlib.sha256(data).digest()


class Passkeys(unittest.TestCase):
    def setUp(self):
        self.src = json.loads((ROOT/'passkeys/vectors.json').read_bytes())
        self.keys = {}
        for case in self.src['positive']:
            reg = case['registration']
            key = decode(bytes.fromhex(reg['coseKey']))
            if case['algorithm']=='ES256':
                self.assertEqual((key[1],key[3],key[-1]),(2,-7,1))
                pub = ec.EllipticCurvePublicNumbers(int.from_bytes(key[-2],'big'),int.from_bytes(key[-3],'big'),ec.SECP256R1()).public_key()
            else:
                self.assertEqual((key[1],key[3],key[-1]),(1,-8,6))
                pub = ed25519.Ed25519PublicKey.from_public_bytes(key[-2])
            self.keys[case['algorithm']] = pub

    def test_registration(self):
        for case in self.src['positive']:
            r = case['registration']
            client = json.loads(r['clientDataJSON'])
            self.assertEqual(client,dict(type='webauthn.create',crossOrigin=False,challenge=self.src['challenge'],origin=self.src['origin']))
            auth = bytes.fromhex(r['authData'])
            self.assertEqual(decode(bytes.fromhex(r['attestationObject'])),dict(fmt='none',attStmt={},authData=auth))
            reader = Wire(auth)
            self.assertEqual(reader.take(32),sha(self.src['rpId'].encode()))
            self.assertEqual(reader.integer(1),0x45)
            self.assertEqual(reader.take(20),bytes(20))
            self.assertEqual(reader.take(reader.integer(2)).hex(),case['assertion']['credentialId'])
            self.assertEqual(reader.read().hex(),r['coseKey'])

    def decision(self,a):
        rp = a['rpId']
        try:
            ipaddress.ip_address(rp)
        except ValueError:
            pass
        else:
            return 'ipLiteral'
        psl = ctypes.CDLL(ctypes.util.find_library('psl'))
        psl.psl_builtin.restype = ctypes.c_void_p
        psl.psl_is_public_suffix.argtypes = [ctypes.c_void_p,ctypes.c_char_p]
        if psl.psl_is_public_suffix(psl.psl_builtin(),rp.encode()):
            return 'publicSuffix'
        client = json.loads(a['clientDataJSON'])
        host = urlsplit(client['origin']).hostname
        if rp!=self.src['rpId'] or not (host==rp or host.endswith('.'+rp)):
            return 'rpMismatch'
        self.assertEqual(client['origin'],self.src['origin'])
        self.assertEqual(client['challenge'],self.src['challenge'])
        self.assertEqual(client['type'],'webauthn.get')
        if client['crossOrigin']:
            return 'crossOrigin'
        auth = bytes.fromhex(a['authData'])
        self.assertEqual(auth[:32],sha(rp.encode()))
        self.assertEqual(auth[33:],bytes.fromhex('00000001'))
        if not auth[32]&4:
            return 'missingUV'
        if not auth[32]&1:
            return 'missingUP'
        message = auth + sha(a['clientDataJSON'].encode())
        args = (ec.ECDSA(hashes.SHA256()),) if a['algorithm']=='ES256' else ()
        try:
            self.keys[a['algorithm']].verify(bytes.fromhex(a['signature']),message,*args)
        except InvalidSignature:
            return 'invalidSignature'
        return 'allow'

    def test_assertions(self):
        for case in self.src['positive']:
            self.assertEqual(self.decision(case['assertion']),'allow')

    def test_rejection_reasons(self):
        for case in self.src['negative']:
            with self.subTest(reason=case['expectedError']):
                self.assertEqual(self.decision(case['assertion']),case['expectedError'])


class DeveloperProtocols(unittest.TestCase):
    def setUp(self):
        self.src = json.loads((ROOT/'devtools/vectors.json').read_bytes())

    def test_ssh(self):
        def frame(name,kind):
            r = Wire(bytes.fromhex(self.src['ssh'][name]))
            packet = Wire(r.string())
            r.end()
            self.assertEqual(packet.integer(1),kind)
            return packet
        frame('requestIdentities',11).end()
        identities = frame('identitiesAnswer',12)
        self.assertEqual(identities.integer(4),1)
        key_blob = identities.string()
        key = Wire(key_blob)
        self.assertEqual(key.string(),b'ssh-ed25519')
        public = ed25519.Ed25519PublicKey.from_public_bytes(key.string())
        key.end()
        self.assertEqual(identities.string(),b'pv_fixture_ssh')
        identities.end()
        request = frame('signRequest',13)
        self.assertEqual(request.string(),key_blob)
        message = request.string()
        self.assertEqual(request.integer(4),0)
        request.end()
        reply = frame('signResponse',14)
        signature = Wire(reply.string())
        reply.end()
        self.assertEqual(signature.string(),b'ssh-ed25519')
        public.verify(signature.string(),message)
        signature.end()

    def test_git(self):
        for v in self.src['git']:
            fields = {}
            accepted = True
            self.assertTrue(v['stdin'].endswith('\n\n'))
            for line in v['stdin'][:-2].split('\n'):
                name,sep,val = line.partition('=')
                if not sep or name in fields:
                    accepted = False
                fields[name] = val
            accepted &= fields.get('protocol')=='https' and fields.get('host')=='example.test' and fields.get('path')=='fixture.git'
            self.assertEqual('allow' if accepted else 'reject',v['decision'])
            result = 'username=fixture-user@example.test\npassword=pv_fixture_git\n\n' if accepted and v['operation']=='get' else ''
            self.assertEqual(result,v['stdout'])

    def test_mcp(self):
        for v in self.src['mcp']:
            allowed = all(v['grant'][k]==v['request'][k] for k in ('client','item','vault','operation'))
            self.assertEqual('allow' if allowed else 'deny',v['decision'])
