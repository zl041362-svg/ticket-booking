"""Validate the 90 expected rounds and archive token-free, comparable per-round records."""
from collections import Counter
from pathlib import Path
import argparse
import hashlib
import json
import re


parser=argparse.ArgumentParser()
parser.add_argument('log',type=Path)
parser.add_argument('output',type=Path)
parser.add_argument('--mode',choices=['trial','formal'],default='formal')
args=parser.parse_args()
expected_old=1 if args.mode=='trial' else 20
expected_new=1 if args.mode=='trial' else 5
raw=args.log.read_text(encoding='utf-8-sig',errors='strict').splitlines()
rounds=[];passes=[];cross=[]
for line in raw:
    if line.startswith(('M41 ROUND ','M59 ROUND ')):
        rounds.append(json.loads(line.split(' ',2)[2]))
    elif line.startswith(('M41 PASS ','M59 PASS ')):
        passes.append(tuple(line.split()[2:]))
    elif line.startswith('M41 CROSS '):cross.append(json.loads(line.split(' ',2)[2]))
keys=[]
for row in rounds:
    if row['scenario'].startswith('CLOSURE_'):
        key=(row['scenario'],row['first'],str(row['round']))
        assert row['lockWaitObserved'] is True and len(row['actions'])==2
    else:key=(row['scenario'],str(row['round']))
    keys.append(key)
    assert all(action.get('status') is None or action['status']<500 for action in row['actions'])
expected={(scenario,str(i)) for scenario in ('LAST_SEAT','PAYMENT_EXPIRY','REFUND_REDEMPTION') for i in range(1,expected_old+1)}
expected|={(scenario,first,str(i)) for scenario in ('CLOSURE_BOOK','CLOSURE_PAY','CLOSURE_REDEEM') for first in ('TRADE','CLOSURE') for i in range(1,expected_new+1)}
assert len(keys)==len(expected) and set(keys)==expected
assert len(passes)==len(expected) and set(passes)==expected
assert len(cross)==1 and any('BUILD SUCCESS' in line for line in raw)
ticket_pattern=re.compile(r'ET-[0-9A-Fa-f]{32}')
def redact(value):
    if isinstance(value,str):return ticket_pattern.sub(lambda match:'ticket-sha256:'+hashlib.sha256(match.group().encode()).hexdigest()[:24],value)
    if isinstance(value,list):return [redact(item) for item in value]
    if isinstance(value,dict):return {k:redact(v) for k,v in value.items()}
    return value
args.output.mkdir(parents=True,exist_ok=False)
ndjson=args.output/'rounds.ndjson'
ndjson.write_text(''.join(json.dumps(redact(row),ensure_ascii=False,separators=(',',':'))+'\n' for row in rounds),encoding='utf8',newline='\n')
(args.output/'cross.json').write_text(json.dumps(redact(cross[0]),ensure_ascii=False,indent=2)+'\n',encoding='utf8')
counts=Counter((row['scenario']+':'+row['first']) if 'first' in row else row['scenario'] for row in rounds)
summary={'mode':args.mode,'roundCount':len(rounds),'groups':dict(counts),'passed':len(passes),'systemFailures':0,
         'observedClosureLockWaits':sum(bool(row.get('lockWaitObserved')) for row in rounds),'crossAttractionClose':True,
         'rawLogSha256':hashlib.sha256(args.log.read_bytes()).hexdigest(),'redactedRoundsSha256':hashlib.sha256(ndjson.read_bytes()).hexdigest()}
(args.output/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
print(json.dumps(summary,ensure_ascii=False))
