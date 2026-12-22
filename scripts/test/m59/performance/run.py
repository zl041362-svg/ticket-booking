"""M5.9 five-workload JMeter protocol, isolated MySQL and per-round JVM/schema."""
import argparse
import calendar
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta, timezone
import csv
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import socket
import statistics
import subprocess
import sys
import time
from urllib import request, error
from uuid import uuid4

import psutil

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[3]
sys.dont_write_bytecode = True
sys.path.insert(0, str(REPO / 'scripts/m42'))
import measure

BJ = timezone(timedelta(hours=8))
FLAGS = getattr(subprocess, 'CREATE_NO_WINDOW', 0)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write(path, value):
    measure.write_json(path, value)


def read(path):
    return measure.read_json(path)


def port_free(port):
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', port))


def stop(process):
    if process and process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=10)


class Runner:
    def __init__(self, args):
        self.args = args
        self.protocol = read(HERE / 'protocol.json')
        self.jar = Path(args.jar).resolve(strict=True)
        self.java = Path(args.java).resolve(strict=True)
        self.mysql = Path(args.mysql).resolve(strict=True)
        self.jmeter = Path(args.jmeter).resolve(strict=True)
        self.root = Path(args.resume or args.output).resolve()
        self.private = None
        self.db = None
        self.db_owner = None
        self.app = None
        self.base = f'http://127.0.0.1:{args.http_port}'
        self.mysql_args = ['--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',str(args.mysql_port),'-u','root',
                           '--default-character-set=utf8mb4','--batch','--skip-column-names','--raw']
        self.protocol_sha = digest(HERE / 'protocol.json')
        self.plan_sha = digest(REPO / 'scripts/m42/performance.jmx')
        if args.resume:
            self.private = read(self.root / 'private-fixture.json')
            env = read(self.root / 'environment.json')
            assert env['jarSha256'] == digest(self.jar) and env['protocolSha256'] == self.protocol_sha
            assert env['jmeterPlanSha256'] == self.plan_sha and env['candidate'] == args.candidate
        else:
            self.root.mkdir(parents=True, exist_ok=False)
            uid = uuid4().hex[:12]
            self.private = {'batch': uid, 'databaseUser': 'm59'+uid, 'databasePassword': uuid4().hex,
                            'adminUser': 'm59adm'+uid[:8], 'adminPassword': uuid4().hex, 'tokens': []}
            write(self.root / 'protocol.json', self.protocol)
            write(self.root / 'environment.json', {
                'candidate': args.candidate, 'jarSha256': digest(self.jar), 'protocolSha256': self.protocol_sha,
                'jmeterPlanSha256': self.plan_sha, 'prepareSha256': digest(HERE/'prepare.groovy'),
                'classifySha256': digest(HERE/'classify.groovy'), 'jmeterJarSha256': digest(self.jmeter),
                'java': str(self.java), 'mysqlBin': str(self.mysql), 'jmeter': str(self.jmeter),
                'cpuCount': psutil.cpu_count(), 'memoryBytes': psutil.virtual_memory().total,
                'startedAtUtc': datetime.now(timezone.utc).isoformat(), 'mysqlPort': args.mysql_port, 'httpPort': args.http_port})

    def mysql_cmd(self, extra=(), **kwargs):
        return subprocess.run([str(self.mysql/'mysql.exe'),*self.mysql_args,*extra], check=True, creationflags=FLAGS, **kwargs)

    def sql(self, statement, schema=None):
        result = self.mysql_cmd([schema] if schema else [], input=statement.encode('utf8'), stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        return result.stdout.decode('utf8').strip()

    def start_db(self):
        port_free(self.args.mysql_port)
        port_free(self.args.http_port)
        data = self.root / 'mysql-data'
        if not self.args.resume:
            data.mkdir()
            with (self.root/'mysql-init.log').open('wb') as log:
                subprocess.run([str(self.mysql/'mysqld.exe'),'--no-defaults','--initialize-insecure','--datadir=.','--console'],
                               cwd=data,stdout=log,stderr=subprocess.STDOUT,check=True,creationflags=FLAGS)
        with (self.root/'mysql-server.log').open('ab') as log:
            self.db=subprocess.Popen([str(self.mysql/'mysqld.exe'),'--no-defaults','--standalone','--console','--datadir=.',
                '--pid-file=m59.pid','--bind-address=127.0.0.1',f'--port={self.args.mysql_port}','--mysqlx=OFF','--skip-log-bin'],
                cwd=data,stdout=log,stderr=subprocess.STDOUT,creationflags=FLAGS)
        deadline=time.monotonic()+45
        while time.monotonic()<deadline:
            if self.db.poll() is not None: raise RuntimeError('isolated MySQL exited')
            try:
                if self.sql('SELECT VERSION()').startswith('8.4.'):
                    pid=int((data/'m59.pid').read_text().strip())
                    owner=psutil.Process(pid)
                    if pid != self.db.pid and owner.ppid()!=self.db.pid: raise RuntimeError('MySQL PID mismatch')
                    if not any(c.status=='LISTEN' and c.laddr.ip=='127.0.0.1' and c.laddr.port==self.args.mysql_port for c in owner.net_connections('tcp')):
                        raise RuntimeError('MySQL listener ownership mismatch')
                    self.db_owner=pid
                    break
            except (subprocess.CalledProcessError,FileNotFoundError):
                time.sleep(.3)
        else: raise RuntimeError('MySQL readiness timeout')
        if not self.args.resume:
            self.sql(f"CREATE USER '{self.private['databaseUser']}'@'127.0.0.1' IDENTIFIED BY '{self.private['databasePassword']}';")
        env=read(self.root/'environment.json');env['mysqlVersion']=self.sql('SELECT VERSION()');write(self.root/'environment.json',env)

    def stop_db(self):
        stop(self.app);self.app=None
        if self.db:
            pid_file=self.root/'mysql-data/m59.pid'
            if pid_file.exists() and self.db_owner is None:
                pid=int(pid_file.read_text().strip())
                if psutil.pid_exists(pid) and (pid==self.db.pid or psutil.Process(pid).ppid()==self.db.pid):self.db_owner=pid
            if self.db_owner and psutil.pid_exists(self.db_owner) and pid_file.exists() and int(pid_file.read_text().strip())==self.db_owner:
                subprocess.run([str(self.mysql/'mysqladmin.exe'),'--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',str(self.args.mysql_port),'-uroot','shutdown'],
                               stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,creationflags=FLAGS,timeout=25)
                try: psutil.Process(self.db_owner).wait(timeout=25)
                except psutil.NoSuchProcess: pass
                except psutil.TimeoutExpired:
                    psutil.Process(self.db_owner).terminate();psutil.Process(self.db_owner).wait(timeout=10)
                stop(self.db)
            else: stop(self.db)
        write(self.root/'service-stop.json',{'backendStopped':self.app is None,'mysqlStopped':self.db_owner is None or not psutil.pid_exists(self.db_owner)})

    def create_schema(self, name, dump=None):
        assert name.isalnum()
        user=self.private['databaseUser']
        self.sql(f"CREATE DATABASE {name} CHARACTER SET utf8mb4; GRANT ALL PRIVILEGES ON {name}.* TO '{user}'@'127.0.0.1';")
        if dump:
            with dump.open('rb') as source:
                self.mysql_cmd([name],stdin=source,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)

    def dump_schema(self, name, target):
        with target.open('wb') as output:
            subprocess.run([str(self.mysql/'mysqldump.exe'),'--no-defaults','--protocol=TCP','-h','127.0.0.1','-P',str(self.args.mysql_port),'-uroot',
                '--default-character-set=utf8mb4','--single-transaction','--no-tablespaces','--set-gtid-purged=OFF','--triggers',name],
                stdout=output,stderr=subprocess.PIPE,check=True,creationflags=FLAGS)

    def start_app(self, schema, directory):
        port_free(self.args.http_port)
        env={**os.environ,'TICKET_DB_URL':f'jdbc:mysql://127.0.0.1:{self.args.mysql_port}/{schema}',
             'TICKET_DB_USER':self.private['databaseUser'],'TICKET_DB_PASSWORD':self.private['databasePassword'],
             'TICKET_ADMIN_USERNAME':self.private['adminUser'],'TICKET_ADMIN_PASSWORD':self.private['adminPassword'],
             'SPRING_PROFILES_ACTIVE':'local','SERVER_PORT':str(self.args.http_port),'SERVER_ADDRESS':'127.0.0.1',
             'TICKET_MEDIA_ROOT':str(directory/'media'),'TICKET_NEARBY_MODE':'disabled'}
        with (directory/'server.log').open('wb') as stdout,(directory/'server-error.log').open('wb') as stderr:
            self.app=subprocess.Popen([str(self.java),'-Xms256m','-Xmx768m','-Duser.timezone=Asia/Shanghai','-jar',str(self.jar)],
                                      cwd=directory,env=env,stdout=stdout,stderr=stderr,creationflags=FLAGS)
        deadline=time.monotonic()+60
        while time.monotonic()<deadline:
            if self.app.poll() is not None: raise RuntimeError('backend exited during startup')
            try:
                if self.call('GET','/actuator/health',outside=True)['status']=='UP':
                    if self.sql('SELECT COUNT(*) FROM accounts WHERE role=\'ADMIN\'',schema)=='1': return
            except (OSError,ValueError,AssertionError): pass
            time.sleep(.3)
        raise RuntimeError('backend readiness timeout')

    def call(self, method, path, body=None, token=None, expected=200, outside=False):
        url=self.base+('' if outside else '/api/v1')+path
        headers={'Accept':'application/json'}
        if token: headers['Authorization']='Bearer '+token
        if body is not None: headers['Content-Type']='application/json'
        req=request.Request(url,data=json.dumps(body,ensure_ascii=False).encode('utf8') if body is not None else None,headers=headers,method=method)
        try:
            with request.urlopen(req,timeout=15) as response:
                if response.status != expected: raise AssertionError(f'{method} {path}: {response.status} expected {expected}')
                return json.loads(response.read())
        except error.HTTPError as exc:
            if exc.code==expected: return json.loads(exc.read())
            raise RuntimeError(f'{method} {path}: HTTP {exc.code} {exc.read().decode("utf8",errors="replace")[:250]}') from None

    def state(self,schema):
        code=self.protocol['bookingSession']
        return json.loads(self.sql(f"""SELECT JSON_OBJECT(
            'capacity',s.capacity,'available',s.available_count,'reserved',s.reserved_count,'sold',s.sold_count,
            'orders',(SELECT COUNT(*) FROM ticket_orders),'reservationEvents',(SELECT COUNT(*) FROM session_quota_events WHERE event_kind='ORDER_RESERVED'),
            'releaseEvents',(SELECT COUNT(*) FROM session_quota_events WHERE event_kind='ORDER_CLOSED'),
            'payments',(SELECT COUNT(*) FROM mock_payments),'tickets',(SELECT COUNT(*) FROM electronic_tickets),
            'tourists',(SELECT COUNT(*) FROM accounts WHERE role='TOURIST'),'tokenSessions',(SELECT COUNT(*) FROM account_sessions),
            'attractions',(SELECT COUNT(*) FROM attractions),'sessions',(SELECT COUNT(*) FROM visit_sessions),
            'ticketTypes',(SELECT COUNT(*) FROM session_ticket_types),'quotaCreation',(SELECT COUNT(*) FROM session_quota_events WHERE event_kind IN ('CREATED','BASELINE')),
            'migrations',(SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NOT NULL AND success=1),
            'repeatableSeeds',(SELECT COUNT(*) FROM flyway_schema_history WHERE version IS NULL AND success=1),
            'failedMigrations',(SELECT COUNT(*) FROM flyway_schema_history WHERE success=0)) FROM visit_sessions s WHERE code='{code}'""",schema))

    def seed_catalog(self, schema, first):
        manifest={'home':{},'calendar':{}}
        sites=[f'M59P{i:02d}' for i in range(1,21)]
        last=first+timedelta(days=29)
        rows=[];ticket_rows=[]
        for i,site in enumerate(sites,1):
            rows.append(f"INSERT INTO attractions(code,name,region,description,opening_hours,notice,refund_rule) VALUES ('{site}','M59-PERF {site}','TEST','Load fixture','08:00-18:00','','');")
            for day in range(30):
                d=first+timedelta(days=day)
                sessions=[]
                for j,(start,end) in enumerate([('09:00:00','10:00:00'),('13:00:00','14:00:00')]):
                    code=f'{site}-{day+1:02d}-{j+1}'
                    quota=40+i+j*20+day%3; price=5000+i*100+day*10+j*500
                    rows.append(f"INSERT INTO visit_sessions(code,attraction_id,starts_at,ends_at,sales_cutoff_at,capacity) SELECT '{code}',id,'{d} {start}','{d} {end}','{d} 07:00:00',{quota} FROM attractions WHERE code='{site}';")
                    types=[]
                    for tc,amount in [('ADULT',price+2000),('STUDENT',price)]:
                        ticket_rows.append(f"INSERT INTO session_ticket_types(session_id,code,name,unit_price_fen,refund_rule,refund_policy_code) SELECT id,'{tc}','{tc}',{amount},'test','NO_REFUND' FROM visit_sessions WHERE code='{code}';")
                        types.append({'code':tc,'unitPriceFen':amount,'refundPolicyCode':'NO_REFUND'})
                    sessions.append({'sessionCode':code,'status':'AVAILABLE','available':quota,'minPriceFen':price,'ticketTypes':types})
                item={'code':site,'available':sum(s['available'] for s in sessions),'minPriceFen':sessions[0]['minPriceFen'],'status':'AVAILABLE'}
                manifest['home'].setdefault(str(d),[]).append(item)
                manifest['calendar'].setdefault(f'{site}/{d:%Y-%m}',{})[str(d)]={'date':str(d),'status':'AVAILABLE',
                    'availableSessionCount':2,'available':item['available'],'minPriceFen':item['minPriceFen'],'nextAvailableDate':None,'sessions':sessions}
        self.sql('\n'.join(rows+ticket_rows)+"\nINSERT INTO session_quota_events(session_id,event_kind,occurred_at_utc,capacity,reserved_count,sold_count) SELECT id,'CREATED',UTC_TIMESTAMP(6),capacity,0,0 FROM visit_sessions WHERE code LIKE 'M59P%';",schema)
        for key,days in list(manifest['calendar'].items()):
            year,month=map(int,key.split('/')[1].split('-'))
            all_days=[]
            for n in range(1,calendar.monthrange(year,month)[1]+1):
                d=date(year,month,n)
                all_days.append(days.get(str(d),{'date':str(d),'status':'NO_SESSION','availableSessionCount':0,'available':0,'minPriceFen':None,
                    'nextAvailableDate':str(first) if d<first and (first-d).days<=30 else None,'sessions':[]}))
            manifest['calendar'][key]=all_days
        assert len(manifest['home'])==30 and all(len(items)==20 for items in manifest['home'].values())
        assert self.sql("SELECT COUNT(*) FROM visit_sessions WHERE code LIKE 'M59P%'",schema)=='1200'
        assert self.sql("SELECT COUNT(*) FROM session_ticket_types t JOIN visit_sessions s ON s.id=t.session_id WHERE s.code LIKE 'M59P%'",schema)=='2400'
        assert self.sql("SELECT COUNT(*) FROM session_quota_events e JOIN visit_sessions s ON s.id=e.session_id WHERE s.code LIKE 'M59P%'",schema)=='1200'
        return manifest

    def build_seeds(self):
        batch=self.private['batch'];seed_dir=self.root/'seed';seed_dir.mkdir()
        base='m59'+batch+'base';self.create_schema(base);self.start_app(base,seed_dir)
        try:
            p=self.private;admin=self.call('POST','/admin/auth/login',{'username':p['adminUser'],'password':p['adminPassword']})['token']
            start=datetime.now(BJ).replace(hour=10,minute=0,second=0,microsecond=0)+timedelta(days=14)
            code=self.protocol['bookingSession']
            self.call('POST','/admin/sessions',{'requestId':'m59-seed-session','sessionCode':code,'attractionCode':'QINGLAN',
                'startsAt':start.isoformat(),'endsAt':(start+timedelta(hours=1)).isoformat(),'salesCutoffAt':(start-timedelta(minutes=5)).isoformat(),
                'capacity':100000,'reason':'M5.9 performance fixture'},admin,201)
            self.call('POST',f'/admin/sessions/{code}/ticket-types',{'requestId':'m59-seed-type','code':'ADULT','name':'普通票',
                'unitPriceFen':8000,'refundPolicyCode':'FULL_REFUND_BEFORE_START'},admin,201)
            for i in range(12):
                credentials={'username':f'm59load{i:02d}','password':uuid4().hex}
                self.call('POST','/auth/register',credentials,expected=201)
                p['tokens'].append(self.call('POST','/auth/login',credentials)['token'])
            manifest={'query':{code:self.call('GET','/sessions/'+code)['quota'] for code in self.protocol['querySessions']}}
        finally: stop(self.app);self.app=None
        self.dump_schema(base,seed_dir/'base.sql')
        baseline=self.state(base)
        assert baseline['migrations']==23 and baseline['repeatableSeeds']==6 and baseline['failedMigrations']==0
        assert baseline['orders']==0 and baseline['tourists']==12 and baseline['available']==100000
        cat='m59'+batch+'cat';self.create_schema(cat,seed_dir/'base.sql')
        manifest.update(self.seed_catalog(cat,datetime.now(BJ).date()+timedelta(days=2)))
        self.dump_schema(cat,seed_dir/'catalog.sql')
        hist='m59'+batch+'hist';self.create_schema(hist,seed_dir/'base.sql')
        hist_dir=seed_dir/'history-app';hist_dir.mkdir();self.start_app(hist,hist_dir)
        try:
            def create_history(index):
                token=self.private['tokens'][index]
                for i in range(100):
                    req=f'm59-hist-{index}-{i}'
                    order=self.call('POST','/orders',{'requestId':req,'sessionCode':self.protocol['bookingSession'],'ticketTypeCode':'ADULT',
                        'quantity':1,'expectedUnitPriceFen':8000,'expectedPolicyCode':'FULL_REFUND_BEFORE_START'},token,201)
                    self.call('POST','/orders/'+order['orderNo']+'/cancel',{'requestId':req+'-cancel'},token)
                pages=[];cursor=''
                for page in range(5):
                    result=self.call('GET','/orders?limit=20&statusGroup=ALL'+cursor,token=token)
                    assert len(result['items'])==20 and all(row['status']=='CLOSED' for row in result['items'])
                    pages.append([row['orderNo'] for row in result['items']])
                    cursor='&cursor='+result['nextCursor'] if result['nextCursor'] else ''
                    assert bool(cursor)==(page<4)
                assert len(set(sum(pages,[])))==100
                return pages
            with ThreadPoolExecutor(max_workers=12) as pool: manifest['history']=list(pool.map(create_history,range(12)))
        finally: stop(self.app);self.app=None
        history=self.state(hist)
        assert history['orders']==1200 and history['reservationEvents']==1200 and history['releaseEvents']==1200 and history['available']==100000
        self.dump_schema(hist,seed_dir/'orders.sql')
        write(self.root/'expected.json',manifest)
        write(self.root/'fixture-state.json',{'base':baseline,'catalog':self.state(cat),'orders':history})
        write(self.root/'private-fixture.json',self.private)
        print('SEEDS_READY 1200 sessions / 2400 ticket types / 1200 history orders',flush=True)

    def assess(self,directory):
        cfg=read(directory/'params.json');rows=measure.read_samples(directory/'samples.jtl')
        assert rows,'no samples'
        anchor_set={int(r['anchorMs']) for r in rows};assert len(anchor_set)==1
        anchor=next(iter(anchor_set));begin=anchor+1000*cfg['warmupSeconds'];end=begin+1000*cfg['sampleSeconds']
        phases={'warmup':[],'formal':[],'tail':[]}
        for row in rows:
            t=int(row['timeStamp']);assert t>=anchor
            phases['warmup' if t<begin else 'formal' if t<end else 'tail'].append(row)
        formal=phases['formal'];threads=Counter(r['threadName'] for r in formal)
        issues=[]
        if not phases['warmup'] or not phases['tail'] or len(threads)!=cfg['jmeter']['threads'] or set(threads)!={r['threadName'] for r in phases['tail']}:
            issues.append('incomplete window or thread coverage')
        if any(row['businessOutcome']!='SUCCESS' for row in rows):issues.append('unexpected response in prequalified workload')
        initial=read(directory/'initial.json');after=read(directory/'after.json');scenario=cfg['jmeter']['scenario']
        ledger=None
        if scenario=='booking':
            with (directory/'booking-ledger.tsv').open(encoding='utf8',newline='') as file: ledger=list(csv.DictReader(file,delimiter='\t'))
            expected={r['requestId']:r['orderNo'] for r in rows if r['businessOutcome']=='SUCCESS'}
            actual={r['requestId']:r['orderNo'] for r in ledger}
            if len(expected)!=len(rows) or actual!=expected or len(actual)!=len(ledger) or any(r['status']!='PENDING_PAYMENT' or r['quantity']!='1' or r['reservationEvents']!='1' for r in ledger):
                issues.append('booking receipt or reservation ledger mismatch')
            if after['orders']!=len(ledger) or after['reservationEvents']!=len(ledger) or after['reserved']!=len(ledger) or after['sold']!=0 or after['available']!=initial['available']-len(ledger):issues.append('quota delta mismatch')
        elif initial!=after:issues.append('read-only workload changed database counts')
        if scenario=='orders':
            for name in threads:
                if {r['targetSession'] for r in formal if r['threadName']==name}!={'P1','P2','P3','P4','P5'}:issues.append('order page coverage incomplete')
        if scenario=='home' and {r['targetSession'] for r in formal}!=set(read(self.root/'expected.json')['home']):issues.append('date coverage incomplete')
        if scenario=='calendar' and len({r['targetSession'].split('/')[1] for r in formal})<2:issues.append('cross-month coverage incomplete')
        if scenario=='query' and {r['targetSession'] for r in formal}!=set(self.protocol['querySessions']):issues.append('seeded session coverage incomplete')
        if after['capacity']!=after['available']+after['reserved']+after['sold']:issues.append('quota conservation')
        resources=[r for r in read(directory/'resources.json') if begin<=r['epochMs']<end]
        if len(resources)<cfg['sampleSeconds']//2 or not all('driverCpuPctOfHost' in r for r in resources):issues.append('resource sampling incomplete')
        if resources and (max(r.get('driverCpuPctOfHost',0) for r in resources)>=85 or min(r['hostAvailableBytes'] for r in resources)<1024**3):issues.append('driver or host exhausted')
        result={'scenario':scenario,'threads':cfg['jmeter']['threads'],'repeat':cfg['repeat'],'mode':cfg['mode'],'runId':cfg['jmeter']['runId'],
            'window':[begin,end],'windowSeconds':cfg['sampleSeconds'],'formal':measure.metrics(formal,cfg['sampleSeconds']),
            'allRequests':len(rows),'warmupRequests':len(phases['warmup']),'tailRequests':len(phases['tail']),
            'formalThreads':dict(threads),'allPhaseOutcomes':dict(Counter(r['businessOutcome'] for r in rows)),
            'matchedOrderReceipts':len(ledger) if ledger is not None else 0,'initial':initial,'after':after,
            'resourceSamples':len(resources),'hostCpuPeakPct':max((r['hostCpuPct'] for r in resources),default=None),
            'jtlSha256':digest(directory/'samples.jtl'),'issues':issues}
        write(directory/'result.json',result)
        for source in [directory/'samples.jtl',directory/'booking-ledger.tsv']:
            if source.exists():
                with source.open('rb') as raw,source.with_suffix(source.suffix+'.gz').open('wb') as out:
                    with gzip.GzipFile(fileobj=out,mode='wb',filename='',mtime=0) as compressed:shutil.copyfileobj(raw,compressed)
        if issues:raise RuntimeError('; '.join(issues))
        return result

    def run_round(self,mode,scenario,threads,repeat):
        mode_dir=self.root/mode;mode_dir.mkdir(exist_ok=True)
        stem=f'{scenario}-t{threads}-r{repeat}'
        for existing in sorted(mode_dir.glob(stem+'*')):
            if (existing/'result.json').exists() and not read(existing/'result.json')['issues']:
                return read(existing/'result.json')
        directory=mode_dir/stem;attempt=1
        while directory.exists():attempt+=1;directory=mode_dir/f'{stem}-attempt{attempt}'
        directory.mkdir()
        schema='m59'+uuid4().hex[:20]
        seed='catalog' if scenario in ['home','calendar'] else 'orders' if scenario=='orders' else 'base'
        self.create_schema(schema,self.root/'seed'/f'{seed}.sql')
        renewed_sessions=0
        if self.args.renew_expired_sessions:
            # Overnight interruption may outlive the synthetic pre-login sessions.
            # Change only the 12 unrevoked load-account sessions in this fresh schema.
            selector="account_id IN (SELECT id FROM accounts WHERE role='TOURIST' AND username LIKE 'm59load%') AND revoked_at_utc IS NULL"
            assert self.sql(f'SELECT COUNT(*) FROM account_sessions WHERE {selector}',schema)=='12'
            renewed_sessions=int(self.sql(f'SELECT COUNT(*) FROM account_sessions WHERE {selector} AND expires_at_utc<=UTC_TIMESTAMP(6)',schema))
            if renewed_sessions:
                assert renewed_sessions==12, 'partial expiration requires a fresh seed'
                self.sql(f'UPDATE account_sessions SET expires_at_utc=UTC_TIMESTAMP(6)+INTERVAL 8 HOUR WHERE {selector}',schema)
                assert self.sql(f'SELECT COUNT(*) FROM account_sessions WHERE {selector} AND expires_at_utc>UTC_TIMESTAMP(6)',schema)=='12'
        print(f'ROUND {mode} {scenario} {threads} x {repeat} attempt {attempt}',flush=True)
        try:
            self.start_app(schema,directory)
            initial=self.state(schema);expected=read(self.root/'fixture-state.json')[seed]
            if initial!=expected:raise RuntimeError(f'seed state mismatch: {initial} expected {expected}')
            write(directory/'initial.json',initial)
            settings=self.protocol[mode]
            run_id=f'm59-{self.private["batch"]}-{scenario}-{threads}-{repeat}-{attempt}'
            config={'candidate':self.args.candidate,'jarSha256':digest(self.jar),'mode':mode,'repeat':repeat,'schema':schema,
                'renewedSyntheticSessions':renewed_sessions,
                'seed':seed,'serverPid':self.app.pid,'mysqlPid':self.db_owner,'warmupSeconds':settings['warmupSeconds'],
                'sampleSeconds':settings['sampleSeconds'],'tailSeconds':self.protocol['tailSeconds'],'jmeter':{
                    'scenario':scenario,'port':self.args.http_port,'threads':threads,'runId':run_id,'seed':self.protocol['seed'],
                    'rampSeconds':self.protocol['rampSeconds'],'thinkTimeMillis':self.protocol['thinkTimeMillis'],
                    'durationSeconds':settings['warmupSeconds']+settings['sampleSeconds']+self.protocol['tailSeconds'],
                    'bookingSession':self.protocol['bookingSession'],'expectedPath':(self.root/'expected.json').as_posix()}}
            write(directory/'params.json',config)
            old=os.environ.get('TICKET_M42_TOKENS');os.environ['TICKET_M42_TOKENS']=json.dumps(self.private['tokens'])
            try:measure.drive(directory,self.java,self.jmeter,plan=HERE,jmx=REPO/'scripts/m42/performance.jmx')
            finally:
                if old is None:os.environ.pop('TICKET_M42_TOKENS',None)
                else:os.environ['TICKET_M42_TOKENS']=old
            write(directory/'after.json',self.state(schema))
            if scenario=='booking':
                data=self.sql("SELECT o.request_id,o.order_no,o.status,o.quantity,COUNT(e.id) FROM ticket_orders o LEFT JOIN session_quota_events e ON e.order_id=o.id AND e.event_kind='ORDER_RESERVED' GROUP BY o.id ORDER BY o.id",schema)
                (directory/'booking-ledger.tsv').write_text('requestId\torderNo\tstatus\tquantity\treservationEvents\n'+data+'\n',encoding='utf8')
            result=self.assess(directory)
            print(f'PASS {scenario} {threads} {repeat} p95={result["formal"]["p95Millis"]} n={result["formal"]["attempts"]}',flush=True)
            return result
        finally:stop(self.app);self.app=None

    def run_mode(self,mode):
        settings=self.protocol[mode];results=[]
        for thread in settings['threads']:
            for repeat in range(1,settings['repeats']+1):
                for scenario in self.protocol['scenarios']:
                    results.append(self.run_round(mode,scenario,thread,repeat))
        groups=[]
        for scenario in self.protocol['scenarios']:
            for threads in settings['threads']:
                subset=[r for r in results if r['scenario']==scenario and r['threads']==threads]
                p95=[r['formal']['p95Millis'] for r in subset];target=self.protocol['targetsMillis'][scenario]
                successes=sum(r['formal']['successes'] for r in subset);attempts=sum(r['formal']['attempts'] for r in subset)
                errors=sum(r['formal']['unexpectedErrors'] for r in subset);rejections=sum(r['formal']['businessRejections'] for r in subset)
                groups.append({'scenario':scenario,'threads':threads,'rounds':len(subset),'p95MedianMillis':statistics.median(p95),
                    'p95RangeMillis':[min(p95),max(p95)],'targetMillis':target,'targetMet':statistics.median(p95)<=target,
                    'attempts':attempts,'successes':successes,'successThroughput':successes/(len(subset)*settings['sampleSeconds']),
                    'unexpectedErrors':errors,'businessRejections':rejections})
        summary={'mode':mode,'roundCount':len(results),'groups':groups,'allTargetsMet':all(g['targetMet'] and not g['unexpectedErrors'] and not g['businessRejections'] for g in groups)}
        write(self.root/mode/'summary.json',summary)
        print(json.dumps(summary,ensure_ascii=True),flush=True)
        if mode=='formal' and not summary['allTargetsMet']:raise RuntimeError('formal median P95 target not met')

    def run(self):
        print('RUN_ROOT='+str(self.root),flush=True)
        try:
            self.start_db()
            if not self.args.resume:self.build_seeds()
            for mode in ['trial','formal'] if self.args.mode=='both' else [self.args.mode]:self.run_mode(mode)
        finally:self.stop_db()


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--jar',required=True)
    parser.add_argument('--candidate',required=True)
    parser.add_argument('--output',required=True)
    parser.add_argument('--resume')
    parser.add_argument('--renew-expired-sessions',action='store_true',help='renew only the expired 12 synthetic load-account sessions in each new schema after a resumed run')
    parser.add_argument('--mode',choices=['trial','formal','both'],default='both')
    parser.add_argument('--java',default=r'C:\AboutPATH\jdk-17\bin\java.exe')
    parser.add_argument('--mysql',default=r'C:\Users\lz\AppData\Local\TicketBooking\mysql84\mysql-8.4.13-winx64\bin')
    parser.add_argument('--jmeter',default=r'C:\AboutPATH\apache-jmeter-5.6.3\bin\ApacheJMeter.jar')
    parser.add_argument('--mysql-port',type=int,default=33631)
    parser.add_argument('--http-port',type=int,default=18085)
    args=parser.parse_args()
    if args.renew_expired_sessions and not args.resume:parser.error('--renew-expired-sessions requires --resume')
    Runner(args).run()
