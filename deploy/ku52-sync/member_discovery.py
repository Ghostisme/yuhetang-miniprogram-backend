"""Midnight KU52 member discovery with date filtering, durable pages and idempotent receipts.

Uses the installed worker's private session and normal automatic sign-in. Neither
the source system nor the local financial ledger is written by this collector.
"""
from __future__ import annotations
import argparse
import asyncio
import gzip
import hashlib
from contextlib import asynccontextmanager
from datetime import datetime, timedelta
from html.parser import HTMLParser
import json
import os
from pathlib import Path
import re
import sqlite3
import time
from urllib.parse import parse_qs, urlsplit
from worker import CN, MemberQuery, NeedsLogin, AccessStopped, SnapshotError, api, load_config


def iso(value):
    if not isinstance(value, str):
        raise ValueError('TIME_REQUIRES_OFFSET')
    result = datetime.fromisoformat(value)
    if result.tzinfo is None:
        raise ValueError('TIME_REQUIRES_OFFSET')
    return result.astimezone(CN)


def source_time(value):
    if value in (None, '', 0, '0'):
        return ''
    if isinstance(value, bool):
        raise ValueError('SOURCE_TIME_INVALID')
    if re.fullmatch(r'[0-9]{9,11}', str(value)):
        result = datetime.fromtimestamp(int(value), CN)
    else:
        result = datetime.fromisoformat(str(value))
        if result.tzinfo is None:
            result = result.replace(tzinfo=CN)
        result = result.astimezone(CN)
    if not 2000 <= result.year <= datetime.now(CN).year + 1:
        raise ValueError('SOURCE_TIME_INVALID')
    return result.isoformat(timespec='seconds')


def dates(profile):
    values, unknown = [], False
    for key in ('created_at', 'first_card_time'):
        try:
            values.append(source_time(profile.get(key)))
        except (ValueError, OverflowError, TypeError, OSError):
            values.append(''); unknown = True
    return values[0], values[1], unknown or not any(values)


def eligible(profile, start, end):
    created, first, uncertain = dates(profile)
    return uncertain or any(start <= iso(v) < end for v in (created, first) if v)


class Node:
    def __init__(self, tag='', attrs=()):
        self.tag, self.attrs, self.children = tag, dict(attrs), []
    def all(self, predicate):
        for child in self.children:
            if isinstance(child, Node):
                if predicate(child): yield child
                yield from child.all(predicate)
    def text(self):
        return ' '.join(c.text() if isinstance(c, Node) else c for c in self.children if not isinstance(c, Node) or c.tag not in ('script', 'style')).strip()


class MemberPage(HTMLParser):
    VOID = set('area base br col embed hr img input link meta param source track wbr'.split())
    def __init__(self, html):
        super().__init__(convert_charrefs=True)
        self.root=Node(); self.stack=[self.root]; self.feed(html)
    def handle_starttag(self, tag, attrs):
        node=Node(tag,attrs);self.stack[-1].children.append(node)
        if tag not in self.VOID:self.stack.append(node)
    def handle_endtag(self, tag):
        for i in range(len(self.stack)-1,0,-1):
            if self.stack[i].tag==tag:del self.stack[i:];break
    def handle_startendtag(self,tag,attrs):self.stack[-1].children.append(Node(tag,attrs))
    def handle_data(self,data):self.stack[-1].children.append(data)
    def read(self, shop, page):
        selectors=list(self.root.all(lambda n:n.tag=='select' and n.attrs.get('id')=='user_id'))
        if len(selectors)!=1:raise NeedsLogin('SOURCE_MEMBER_SELECTOR_MISSING')
        selected=[n.attrs.get('value') for n in selectors[0].all(lambda n:n.tag=='option' and 'selected' in n.attrs)]
        if selected!=[shop]:raise SnapshotError('SOURCE_SHOP_MISMATCH')
        membership=list(self.root.all(lambda n:n.tag=='select' and n.attrs.get('name')=='Search[have_card]'))
        codes=[n.attrs.get('value') for select in membership for n in select.all(lambda n:n.tag=='option' and 'selected' in n.attrs)]
        if codes!=['20']:raise SnapshotError('SOURCE_MEMBER_FILTER_MISMATCH')
        totals=re.findall(r'共\s*([\d,]+)\s*条记录',self.root.text())
        if not totals or len(set(totals))!=1:raise SnapshotError('SOURCE_CONTROL_TOTAL_MISSING')
        total=int(totals[0].replace(',',''))
        ids=[n.attrs.get('data-member-id','') for n in self.root.all(lambda n:n.tag=='tr' and 'js-member-detail-show' in n.attrs.get('class','').split())]
        if any(not re.fullmatch(r'[0-9]{1,32}',v) for v in ids) or len(ids)!=len(set(ids)) or (total and not ids):
            raise SnapshotError('SOURCE_MEMBER_ROWS_INVALID')
        link=next(self.root.all(lambda n:n.tag=='a' and 'next-page' in n.attrs.get('class','').split()),None)
        following=None
        if link:
            parts=urlsplit(link.attrs.get('href',''))
            if parts.scheme and parts.scheme!='https' or parts.netloc and parts.hostname not in ('ku52.cn','www.ku52.cn') or parts.path!='/app.php/member/member':
                raise SnapshotError('SOURCE_PAGINATION_INVALID')
            values=parse_qs(parts.query).get('page',[])
            if len(values)!=1 or not values[0].isdigit() or int(values[0])!=page+1:raise SnapshotError('SOURCE_PAGINATION_INVALID')
            following=int(values[0])
        return {'ids':ids,'total':total,'next':following}


class DiscoveryQuery(MemberQuery):
    async def read(self, kind, shop, page=None, member=None):
        if not re.fullmatch(r'[0-9]{1,32}',shop):raise SnapshotError('SOURCE_SHOP_INVALID')
        if kind=='list':
            path='/app.php/member/member';params={'user_id':shop,'Search[have_card]':'20','page':str(page)}
        elif kind=='profile' and re.fullmatch(r'[0-9]{1,32}',str(member)):
            path='/app.php/member/member/get-info';params={'memberId':str(member)}
        else:raise SnapshotError('SOURCE_ENDPOINT_NOT_ALLOWED')
        await asyncio.sleep(max(0,self.last_request+.25-time.monotonic()));self.last_request=time.monotonic()
        response=await self.context.get(self.BASE+path,params=params,max_redirects=0,
            headers={'Accept':'text/html' if kind=='list' else 'application/json'})
        try:
            if response.status==401 or 300<=response.status<400 and '/login' in response.headers.get('location','').lower():raise NeedsLogin('SOURCE_LOGIN_REQUIRED')
            if response.status in (403,429,503):raise AccessStopped('SOURCE_ACCESS_STOPPED')
            if response.status!=200:raise SnapshotError('SOURCE_HTTP_ERROR')
            body=await response.body()
            if len(body)>8_000_000:raise SnapshotError('SOURCE_RESPONSE_TOO_LARGE')
            if kind=='list':return MemberPage(body.decode('utf-8-sig')).read(shop,page)
            value=json.loads(body)
            if not isinstance(value,dict) or value.get('status') is not True:
                raise NeedsLogin('SOURCE_PROFILE_LOGIN_REQUIRED')
            profile=value.get('data',{}).get('memberInfo')
            if not isinstance(profile,dict) or str(profile.get('id'))!=str(member) or str(profile.get('user_id'))!=shop:
                raise SnapshotError('SOURCE_IDENTITY_MISMATCH')
            # The profile includes the operator account; never retain that unrelated object.
            preserved={k:v for k,v in profile.items() if k!='user_info'}
            # Reserve source card types/status/raw amounts without creating any ledger entries.
            preserved['_sourceCardList']=value.get('data',{}).get('cardList',[])
            return preserved
        finally:await response.dispose()


class Checkpoints:
    def __init__(self,path):
        path=Path(path)
        if path.is_symlink():raise ValueError('PRIVATE_PATH_INVALID')
        path.parent.mkdir(parents=True,exist_ok=True)
        self.db=sqlite3.connect(path);self.db.row_factory=sqlite3.Row
        os.chmod(path,0o600)
        self.db.executescript('''
        CREATE TABLE IF NOT EXISTS watermark(shop TEXT PRIMARY KEY,through TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS run(shop TEXT PRIMARY KEY,start TEXT NOT NULL,until TEXT NOT NULL,page INTEGER NOT NULL,expected INTEGER,started TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS listed(shop TEXT,until TEXT,member TEXT,PRIMARY KEY(shop,until,member));
        CREATE TABLE IF NOT EXISTS profiles(shop TEXT,member TEXT,payload TEXT NOT NULL,checked TEXT NOT NULL,PRIMARY KEY(shop,member));
        CREATE TABLE IF NOT EXISTS historical(shop TEXT,member TEXT,before TEXT NOT NULL,PRIMARY KEY(shop,member));
        CREATE TABLE IF NOT EXISTS metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL);
        ''')
    def window(self,shop,since,end,overlap):
        row=self.db.execute('SELECT * FROM run WHERE shop=?',(shop,)).fetchone()
        if row:return dict(row)
        mark=self.db.execute('SELECT through FROM watermark WHERE shop=?',(shop,)).fetchone()
        if mark and iso(mark[0])>=end:return None
        start=max(since,iso(mark[0])-timedelta(days=overlap)) if mark else since
        if start>=end:return None
        with self.db:
            self.db.execute('INSERT INTO run VALUES(?,?,?,1,NULL,?)',(shop,start.isoformat(),end.isoformat(),datetime.now(CN).isoformat()))
        return dict(self.db.execute('SELECT * FROM run WHERE shop=?',(shop,)).fetchone())
    def cached(self,shop,member):
        row=self.db.execute('SELECT * FROM profiles WHERE shop=? AND member=?',(shop,member)).fetchone()
        return (json.loads(row['payload']),iso(row['checked'])) if row else (None,None)
    def save(self,shop,member,profile):
        with self.db:self.db.execute('INSERT OR REPLACE INTO profiles VALUES(?,?,?,?)',(shop,member,json.dumps(profile,ensure_ascii=False),datetime.now(CN).isoformat()))
    def commit_page(self,run,data):
        shop,until=run['shop'],run['until']
        if run['expected'] is not None and run['expected']!=data['total']:
            with self.db:
                self.db.execute('DELETE FROM listed WHERE shop=?',(shop,))
                self.db.execute('UPDATE run SET page=1,expected=NULL WHERE shop=?',(shop,))
            raise SnapshotError('SOURCE_LIST_CHANGED_RESCAN_REQUIRED')
        with self.db:
            for member in data['ids']:self.db.execute('INSERT OR IGNORE INTO listed VALUES(?,?,?)',(shop,until,member))
            seen=self.db.execute('SELECT COUNT(*) FROM listed WHERE shop=? AND until=?',(shop,until)).fetchone()[0]
            if data['next']:
                self.db.execute('UPDATE run SET page=?,expected=? WHERE shop=?',(data['next'],data['total'],shop))
            elif seen==data['total']:
                self.db.execute('INSERT OR REPLACE INTO watermark VALUES(?,?)',(shop,until))
                self.db.execute('DELETE FROM run WHERE shop=?',(shop,));self.db.execute('DELETE FROM listed WHERE shop=?',(shop,))
            else:
                self.db.execute('DELETE FROM listed WHERE shop=?',(shop,));self.db.execute('UPDATE run SET page=1,expected=NULL WHERE shop=?',(shop,))
        if not data['next'] and seen!=data['total']:raise SnapshotError('SOURCE_CONTROL_TOTAL_MISMATCH_RESCAN_REQUIRED')
        return not data['next']
    def status(self):
        return {'watermarks':[dict(r) for r in self.db.execute('SELECT * FROM watermark ORDER BY shop')],
            'pendingWindows':[dict(r) for r in self.db.execute('SELECT * FROM run ORDER BY shop')],
            'cachedProfiles':self.db.execute('SELECT COUNT(*) FROM profiles').fetchone()[0],
            'provenHistoricalMembers':self.db.execute('SELECT COUNT(*) FROM historical').fetchone()[0]}
    def historical_before(self,shop,member,start):
        row=self.db.execute('SELECT before FROM historical WHERE shop=? AND member=?',(shop,member)).fetchone()
        return bool(row and iso(row[0])<=start)
    def seed(self,path,since,shops):
        """Only cache proven pre-baseline members; never advance a discovery watermark."""
        digest=hashlib.sha256(Path(path).read_bytes()).hexdigest()
        if self.db.execute('SELECT 1 FROM metadata WHERE key=?',('seed:'+digest,)).fetchone():return 0
        count=0
        with gzip.open(path,'rt',encoding='utf-8') as stream:raw=stream.read()
        try:
            obj=json.loads(raw)
        except json.JSONDecodeError:obj=None
        if isinstance(obj,dict) and obj.get('schema')==2:
            before=iso(obj['before'])
            if before>since:raise ValueError('SEED_CUTOFF_AFTER_BASELINE')
            with self.db:
                for shop,members in obj['stores'].items():
                    if shop not in shops:continue
                    for member in members:
                        if not re.fullmatch(r'[0-9]{1,32}',str(member)):raise ValueError('SEED_MEMBER_ID_INVALID')
                        count+=self.db.execute('INSERT OR IGNORE INTO historical VALUES(?,?,?)',(shop,str(member),before.isoformat())).rowcount
                self.db.execute('INSERT INTO metadata VALUES(?,?)',('seed:'+digest,str(count)))
            return count
        with self.db:
            for line in raw.splitlines():
                value=json.loads(line);shop=str(value['shop']);member=str(value['member'])
                profile={'id':member,'user_id':shop,'created_at':value['createdAt'],'first_card_time':value['firstCardAt'],'have_card':'20'}
                created,first,uncertain=dates(profile)
                if shop not in shops or uncertain or any(iso(v)>=since for v in (created,first) if v):continue
                count+=self.db.execute('INSERT OR IGNORE INTO profiles VALUES(?,?,?,?)',(shop,member,json.dumps(profile),datetime.now(CN).isoformat())).rowcount
            self.db.execute('INSERT INTO metadata VALUES(?,?)',('seed:'+digest,str(count)))
        return count


def candidate(shop,store,member,profile):
    created,first,uncertain=dates(profile)
    return dict(sourceShop=shop,sourceMember=member,storeId=store,
        name=str(profile.get('name') or '').strip(),phone=str(profile.get('mobile') or '').strip(),
        memberGrade='',haveCardCode=str(profile.get('have_card','')),
        sourceCreatedAt=created,firstCardAt=first,timeUnverified=uncertain,source=profile)


async def collect_pages(config,settings,checkpoints,max_pages,max_seconds,query):
    end=datetime.now(CN).replace(hour=0,minute=0,second=0,microsecond=0)
    since=iso(settings['since']);deadline=time.monotonic()+max_seconds;used=0
    for shop,store in config['stores'].items():
        shop=str(shop)
        if not store.get('storeId'):continue
        while used<max_pages and time.monotonic()<deadline:
            run=checkpoints.window(shop,since,end,settings.get('overlapDays',2))
            if not run:break
            start,until=iso(run['start']),iso(run['until'])
            data=await query.read('list',shop,page=run['page'])
            batch=[]
            for member in data['ids']:
                if time.monotonic()>=deadline:
                    print('DISCOVERY_BATCH_PAUSED page_checkpoint=preserved',flush=True);return
                if checkpoints.historical_before(shop,member,start):continue
                cached,checked=checkpoints.cached(shop,member)
                if cached is not None and not eligible(cached,start,until):continue
                if cached is None or checked<iso(run['started']):
                    profile=await query.read('profile',shop,member=member);checkpoints.save(shop,member,profile)
                else:profile=cached
                if eligible(profile,start,until):batch.append(candidate(shop,store['storeId'],member,profile))
            counts={}
            for i in range(0,len(batch),50):
                result=api(config,'discovery/import',{'from':run['start'],'until':run['until'],'members':batch[i:i+50]})
                if result.get('processed')!=len(batch[i:i+50]):raise SnapshotError('DESTINATION_RECEIPT_INCOMPLETE')
                for key,value in result.get('counts',{}).items():counts[key]=counts.get(key,0)+value
            complete=checkpoints.commit_page(run,data);used+=1
            print('DISCOVERY shop='+shop+' page='+str(run['page'])+' candidates='+str(len(batch))+' counts='+json.dumps(counts,separators=(',',':'))+' complete='+str(complete),flush=True)
            if complete:break
    print('DISCOVERY_BATCH_DONE pages='+str(used),flush=True)


async def run(config,settings,checkpoints,max_pages,max_seconds):
    from session_auth import SessionAuth
    # Fully completed days must not start a source context or attempt a sign-in.
    end=datetime.now(CN).replace(hour=0,minute=0,second=0,microsecond=0)
    if not any(checkpoints.window(str(shop),iso(settings['since']),end,settings.get('overlapDays',2)) for shop,s in config['stores'].items() if s.get('storeId')):
        print('DISCOVERY_IDLE daily_window=complete',flush=True);return
    auth=SessionAuth(config)
    for attempt in range(2):
        try:
            if auth.configured() and auth.blocked():raise NeedsLogin('SERVER_LOGIN_PAUSED')
            async with DiscoveryQuery(config) as query:
                await collect_pages(config,settings,checkpoints,max_pages,max_seconds,query)
            return
        except NeedsLogin:
            if attempt or not auth.configured() or not await auth.recover():raise
    raise NeedsLogin('SOURCE_LOGIN_REQUIRED')


@asynccontextmanager
async def worker_lock(path,timeout=620):
    stream=Path(path).open('a+b');deadline=time.monotonic()+timeout;locked=False
    try:
        while not locked:
            try:
                if os.name=='nt':
                    import msvcrt
                    stream.seek(0);stream.write(b'0');stream.flush();stream.seek(0);msvcrt.locking(stream.fileno(),msvcrt.LK_NBLCK,1)
                else:
                    import fcntl
                    fcntl.flock(stream,fcntl.LOCK_EX|fcntl.LOCK_NB)
                locked=True
            except OSError:
                if time.monotonic()>=deadline:raise SnapshotError('EXISTING_WORKER_BUSY_RETRY_LATER')
                await asyncio.sleep(1)
        yield
    finally:stream.close()


def read_settings(path):
    value=json.loads(Path(path).read_text(encoding='utf-8-sig'));iso(value['since'])
    if value.get('timezone')!='Asia/Shanghai' or value.get('dailyTime')!='00:00':raise ValueError('MIDNIGHT_SHANGHAI_REQUIRED')
    if not isinstance(value.get('overlapDays',2),int) or not 1<=value.get('overlapDays',2)<=7:raise ValueError('OVERLAP_DAYS_INVALID')
    return value


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config',type=Path,required=True)
    parser.add_argument('--settings',type=Path,required=True)
    parser.add_argument('--status',action='store_true')
    parser.add_argument('--seed',type=Path,help='Optional timestamp-only historical cache; never imports identities')
    parser.add_argument('--max-pages',type=int,default=40)
    parser.add_argument('--max-run-seconds',type=int,default=600)
    args=parser.parse_args()
    if not 1<=args.max_pages<=200 or not 60<=args.max_run_seconds<=600:parser.error('invalid batch limits')
    settings=read_settings(args.settings)
    path=args.settings.resolve().parent/'member-discovery.sqlite3'
    checkpoints=Checkpoints(path)
    try:
        if args.seed:
            config=load_config(args.config.resolve())
            print('DISCOVERY_SEEDED profiles='+str(checkpoints.seed(args.seed,iso(settings['since']),{str(k) for k,v in config['stores'].items() if v.get('storeId')})))
            return
        if args.status:
            config=load_config(args.config.resolve())
            print(json.dumps({'schedule':'00:00 Asia/Shanghai','since':settings['since'],'local':checkpoints.status(),'server':api(config,'discovery/status',{})},ensure_ascii=False));return
        async def execute():
            # Share the exact existing worker lock: no concurrent source calls or session renewal.
            async with worker_lock(args.config.resolve().with_suffix('.lock')):
                await run(load_config(args.config.resolve()),settings,checkpoints,args.max_pages,args.max_run_seconds)
        asyncio.run(execute())
    except Exception as exc:
        code=str(exc) if isinstance(exc,(SnapshotError,NeedsLogin,AccessStopped)) and re.fullmatch(r'[A-Z_]+',str(exc)) else type(exc).__name__
        print('DISCOVERY_STOP code='+code+' checkpoint=preserved',flush=True);raise SystemExit(1) from None
    finally:checkpoints.db.close()


if __name__=='__main__':main()
