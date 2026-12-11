"""Build a timestamp-only cache from a READ-ONLY historical collection, never customer imports."""
import argparse,gzip,hashlib,json,sqlite3,sys
from collections import defaultdict
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'deploy/ku52-sync'))
from member_discovery import dates,iso

def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--source',type=Path,required=True);p.add_argument('--since',required=True);p.add_argument('--output',type=Path,required=True);a=p.parse_args()
 since=iso(a.since);shops={'1030','1031','1032','1411','1577','2524','3938','4506','4545'}
 c=sqlite3.connect(a.source.resolve().as_uri()+'?mode=ro',uri=True)
 rows=[];total=0
 for (raw,) in c.execute("SELECT data FROM card_profiles WHERE status='collected'"):
  total+=1;v=json.loads(raw).get('memberInfo',{});shop=str(v.get('user_id',''));member=str(v.get('id',''))
  created,first,uncertain=dates(v)
  if shop not in shops or not member.isdigit() or str(v.get('have_card'))!='20' or uncertain or any(iso(t)>=since for t in (created,first) if t):continue
  rows.append({'shop':shop,'member':member,'createdAt':created,'firstCardAt':first})
 c.close();a.output.parent.mkdir(parents=True,exist_ok=True)
 grouped=defaultdict(list)
 for row in sorted(rows,key=lambda v:(v['shop'],int(v['member']))):grouped[row['shop']].append(int(row['member']))
 # Proof of a pre-baseline membership, not invented creation timestamps. No contact/financial data.
 with a.output.open('wb') as raw,gzip.GzipFile(filename='',mode='wb',fileobj=raw,mtime=0) as out:
  out.write(json.dumps({'schema':2,'before':a.since,'stores':dict(grouped)},separators=(',',':')).encode())
 report={'schema':1,'readOnlySource':str(a.source.resolve()),'profilesExamined':total,'cachedPreBaselineMembers':len(rows),'since':a.since,'advancesWatermark':False,'includesNamesPhonesBalancesCredentials':False,'sha256':hashlib.sha256(a.output.read_bytes()).hexdigest()}
 a.output.with_suffix('.validation.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8');print(json.dumps(report,ensure_ascii=False))
if __name__=='__main__':main()
