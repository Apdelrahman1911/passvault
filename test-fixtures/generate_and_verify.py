"""Run to regenerate and verify the synthetic PassVault corpus in this directory."""
import base64
import csv
import io
import json
import unittest
import uuid
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

from keepass import container, seed
from protocols import devtools, passkeys

ROOT = Path(__file__).resolve().parent


def encoded(value):
    return (json.dumps(value,ensure_ascii=False,indent=2) + '\n').encode()


def zip_bytes(members):
    sink = io.BytesIO()
    with zipfile.ZipFile(sink,'w') as archive:
        for name, body in members.items():
            info = zipfile.ZipInfo(name,(2020,1,1,0,0,0))
            info.create_system = 3
            archive.writestr(info,body,compress_type=zipfile.ZIP_DEFLATED)
    return sink.getvalue()


def csv_bytes(columns, rows, bom=False):
    sink = io.StringIO(newline='')
    writer = csv.writer(sink)
    writer.writerow(columns)
    writer.writerows(rows)
    return sink.getvalue().encode('utf-8-sig' if bom else 'utf-8')


def generate():
    title = 'Fixture بريد ✨'
    url = 'https://login.example.test/'
    other = 'https://account.example.test/'
    user = 'fixture-user@example.test'
    pw = 'pv_fixture_password'
    notes = 'English, "quoted"\nملاحظة 日本語'
    folder = 'Fixture مجلد'
    secret = base64.b32encode(b'pv_fixture_otp_seed!').decode()
    otp = 'otpauth://totp/Fixture:fixture-user?secret='+secret+'&issuer=Fixture'
    login = dict(type='Login',title=title,urls=[url],username=user,password=pw,notes=notes)
    totp = login | dict(totp=otp)
    grouped = totp | dict(folder=folder)
    extra = dict(customFields=[dict(name='Reference',value='pv_fixture_ref:1',hidden=False)])
    full = grouped | dict(urls=[url,other]) | extra
    docs, canonical = {}, {}

    def put(name, body, items):
        docs['interchange/'+name] = body
        canonical[name] = items

    def sheet(name,columns,row,item,bom=False):
        put(name,csv_bytes(columns.split(','),[row],bom),[item])

    common = [title,url,user,pw,notes]
    sheet('google/passwords.csv','name,url,username,password,note',common,login)
    sheet('apple/passwords.csv','Title,URL,Username,Password,Notes,OTPAuth',common+[otp],totp)
    sheet('onepassword/export.csv','Title,Url,Username,Password,Notes,OTPAuth',common+[otp],totp)
    sheet('generic/items.csv','title,url,username,password,notes',common,login,True)
    put('generic/items.json',encoded(dict(items=[grouped])),[grouped])
    sheet('keepass/export.csv','Group,Title,Username,Password,URL,Notes,TOTP',
          [folder,title,user,pw,url,notes,otp],grouped)
    sheet('bitwarden/export.csv','folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp',
          [folder,'0','login',title,notes,'Reference: pv_fixture_ref:1','0',url+'\n'+other,user,pw,otp],
          full | dict(favorite=False,reprompt=0))
    fid = str(uuid.UUID(bytes=seed('folder')[:16]))
    card = dict(cardholderName='Fixture Person',brand='Visa',number='0000000000000000',expMonth='12',expYear='2030',code='000')
    identity = dict(firstName='Fixture',lastName='شخص',email=user)
    entries = [dict(type=1,name=title,notes=notes,login=dict(username=user,password=pw,totp=otp,
               uris=[dict(uri=u,match=None) for u in [url,other]]),fields=[dict(name='Reference',value='pv_fixture_ref:1',type=0)]),
               dict(type=2,name='Fixture note',notes=notes,secureNote=dict(type=0)),
               dict(type=3,name='Fixture card',card=card),dict(type=4,name='Fixture identity',identity=identity)]
    for entry in entries:
        entry.update(folderId=fid,id=str(uuid.UUID(bytes=seed(entry['name'])[:16])))
    put('bitwarden/export.json',encoded(dict(encrypted=False,folders=[dict(id=fid,name=folder)],items=entries)),
        [full | dict(uriMatch=[None,None]),dict(type='SecureNote',title='Fixture note',notes=notes,folder=folder),
         dict(type='CreditCard',title='Fixture card',folder=folder,card=card),
         dict(type='Identity',title='Fixture identity',folder=folder,identity=identity)])
    for raw, normalized in zip(entries, canonical['bitwarden/export.json']):
        normalized.update(sourceItemId=raw['id'], sourceFolderId=fid)

    def ident(label):
        return base64.b32encode(seed(label)[:16]).decode().rstrip('=').lower()

    details = dict(notesPlain=notes,loginFields=[dict(value=v,name=k,type=t,designation=k)
                   for k,v,t in [('username',user,'E'),('password',pw,'P')]],
                   sections=[dict(title='Authentication',name='auth',fields=[
                       dict(id='otp',title='OTP',value=dict(totp=otp))])])
    item = dict(uuid=ident('item'),categoryUuid='001',state='active',favIndex=0,createdAt=1600000000,
                updatedAt=1600000000,overview=dict(title=title,url=url,urls=[dict(label='',url=url)]),details=details)
    account = dict(attrs=dict(uuid=ident('account'),email=user,name='Fixture',accountName='Fixture',domain='https://example.test'),
                   vaults=[dict(attrs=dict(uuid=ident('vault'),name='Fixture vault',type='P'),items=[item])])
    put('onepassword/export.1pux',zip_bytes({'export.attributes':encoded(dict(version=3,
        createdAt=1600000000,description='1Password Unencrypted Export')),'export.data':encoded(dict(accounts=[account]))}),
        [totp | dict(vault='Fixture vault',state='active',favoriteIndex=0,createdAt=1600000000,updatedAt=1600000000)])
    canonical['onepassword/export.1pux'][0].update(
        sourceAccountId=ident('account'), sourceVaultId=ident('vault'), sourceItemId=ident('item'),
        sections=details['sections'], sourceCategory='001')
    root = ET.Element('KeePassFile')
    ET.SubElement(ET.SubElement(root,'Meta'),'Generator').text = 'PassVault fixtures'
    group = ET.SubElement(ET.SubElement(root,'Root'),'Group')
    ET.SubElement(group,'UUID').text = base64.b64encode(seed('group')[:16]).decode()
    ET.SubElement(group,'Name').text = folder
    entry = ET.SubElement(group,'Entry')
    ET.SubElement(entry,'UUID').text = base64.b64encode(seed('entry')[:16]).decode()
    for k,v in zip(['Title','URL','UserName','Password','Notes','otp'],common+[otp]):
        field = ET.SubElement(entry,'String')
        ET.SubElement(field,'Key').text = k
        ET.SubElement(field,'Value').text = v
    xml = ET.tostring(root,encoding='utf-8',xml_declaration=True)
    put('keepass/export.xml',xml,[grouped])
    for version in [3,4]:
        put(f'keepass/export-v{version}.kdbx',container(xml,version),[grouped])
    docs['interchange/expected-canonical.json'] = encoded(canonical)
    prefix = 'interchange/adversarial/'
    docs[prefix+'malformed-truncated.kdbx'] = docs['interchange/keepass/export-v4.kdbx'][:29]
    docs[prefix+'wrong-magic.kdbx'] = b'pv_fixture_invalid_magic'
    docs[prefix+'csv-formula-injection.csv'] = csv_bytes(['name','value'],[
        ['Fixture',v] for v in ['=1','+1','-1','@fixture','\tfixture','\rfixture']])
    docs[prefix+'xml-xxe.xml'] = b'<!DOCTYPE KeePassFile [<!ENTITY fixture SYSTEM "urn:pv_fixture:unresolvable">]><KeePassFile>&fixture;</KeePassFile>'
    docs[prefix+'archive-admission.json'] = encoded([
        dict(member='../escape.txt',expected='reject-path'),dict(compressedBytes=6200,expandedBytes=6291456,expected='reject-ratio')])
    docs['passkeys/vectors.json'] = encoded(passkeys())
    docs['devtools/vectors.json'] = encoded(devtools())
    return docs


if __name__ == '__main__':
    for filename, data in generate().items():
        path = ROOT / filename
        path.parent.mkdir(parents=True,exist_ok=True)
        path.write_bytes(data)
    result = unittest.TextTestRunner().run(unittest.defaultTestLoader.discover(str(ROOT)))
    raise SystemExit(not result.wasSuccessful())
