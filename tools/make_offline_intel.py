#!/usr/bin/env python3
"""Distill OpenASN asn-categories.csv -> compact binary asset.
Format: magic b'OASN1', u32be count, then per row: varint(asn delta), u16be code.
code low 3 bits category: 0 unknown 1 isp 2 hosting 3 business 4 education 5 government
flags: 8 vpn_provider 16 mobile_carrier 32 bad_asn 64 cdn 128 hosting_extra 256 enterprise_gw
"""
import csv, struct, sys
CAT={'':0,'isp':1,'hosting':2,'business':3,'education_research':4,'government_admin':5}
FLAG={'vpn_provider':8,'mobile_carrier':16,'bad_asn':32,'cdn':64,'hosting_extra':128,'enterprise_gw':256}
rows=[]
for r in csv.DictReader(open(sys.argv[1],encoding='utf-8')):
    try: asn=int(r['asn'])
    except: continue
    code=CAT.get(r['category'].strip(),0)
    for f in r['openasn_flags'].split('|'):
        code|=FLAG.get(f.strip(),0)
    rows.append((asn,code))
rows.sort()
out=bytearray(b'OASN1')+struct.pack('>I',len(rows))
prev=0
for asn,code in rows:
    d=asn-prev; prev=asn
    while True:
        b=d&0x7f; d>>=7
        if d: out.append(b|0x80)
        else: out.append(b); break
    out+=struct.pack('>H',code)
open(sys.argv[2],'wb').write(out)
print(len(rows),'rows',len(out),'bytes')
