"""Isolated date/pagination/checkpoint tests. No live source, customer messages or databases."""
import asyncio
import gzip
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import AsyncMock,patch

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'deploy/ku52-sync'))
import member_discovery as D
START=D.iso('2026-11-10T00:00:00+08:00');END=D.iso('2026-12-11T00:00:00+08:00')
def profile(created='2026-12-01T12:00:00+08:00',first='2026-12-01T13:00:00+08:00'):
 return {'id':'100','user_id':'1030','created_at':created,'first_card_time':first,'have_card':'20','name':'合成会员','mobile':'13900008601'}
def html(ids=('100',),total=1,next_page=None):
 return '<select id="user_id"><option value="1030" selected>合成店</option></select><select name="Search[have_card]"><option value="20" selected>会员</option></select><table><thead><th>客户类型</th></thead><tbody>'+''.join('<tr class="js-member-detail-show" data-member-id="'+v+'"></tr>' for v in ids)+'</tbody></table>共 '+str(total)+' 条记录'+('<a class="next-page" href="/app.php/member/member?page='+str(next_page)+'">下一页</a>' if next_page else '')

class TimeTests(unittest.TestCase):
 def test_half_open_window_and_utc_equivalence(self):
  self.assertTrue(D.eligible(profile(START.isoformat(),''),START,END))
  self.assertFalse(D.eligible(profile(END.isoformat(),''),START,END))
  self.assertTrue(D.eligible(profile('2026-11-09T16:00:00Z',''),START,END))
 def test_first_card_can_make_old_contact_a_new_member(self):
  self.assertTrue(D.eligible(profile('2020-01-01T00:00:00+08:00'),START,END))
  self.assertFalse(D.eligible(profile('2020-01-01T00:00:00+08:00','2021-01-01T00:00:00+08:00'),START,END))
 def test_unknown_source_time_is_not_dropped_or_invented(self):
  for value in ('bad',None,True,''):
   with self.subTest(value=value):
    p=profile(value,'');self.assertTrue(D.eligible(p,START,END));self.assertTrue(D.dates(p)[2])
 def test_source_unix_seconds_and_explicit_offset(self):
  self.assertEqual(D.source_time(int(START.timestamp())),START.isoformat(timespec='seconds'))
  self.assertEqual(D.source_time('2026-12-01 12:30:00'),'2026-12-01T12:30:00+08:00')
  self.assertRaises(ValueError,D.iso,'2026-12-01T00:00:00')
 def test_no_financial_fields_are_fabricated(self):
  r=D.candidate('1030','yuyao','100',profile())
  self.assertNotIn('balanceFen',r);self.assertNotIn('originalStoreId',r);self.assertNotIn('money',r)

class PageTests(unittest.TestCase):
 def test_verified_shop_membership_total_and_next_page(self):
  self.assertEqual(D.MemberPage(html(('100','101'),3,2)).read('1030',1),{'ids':['100','101'],'total':3,'next':2})
 def test_empty_member_list_is_valid_only_with_zero_total(self):
  self.assertEqual(D.MemberPage(html((),0)).read('1030',1)['ids'],[])
  self.assertRaises(D.SnapshotError,D.MemberPage(html((),1)).read,'1030',1)
 def test_selected_shop_and_member_filter_cannot_be_ignored(self):
  self.assertRaises(D.SnapshotError,D.MemberPage(html()).read,'1031',1)
  self.assertRaises(D.SnapshotError,D.MemberPage(html().replace('value="20" selected','value="10" selected')).read,'1030',1)
 def test_pagination_cannot_switch_origins_or_skip_pages(self):
  for link in ('https://example.com/app.php/member/member?page=2','/app.php/member/member?page=4','/app.php/member/delete?page=2'):
   with self.subTest(link=link):self.assertRaises(D.SnapshotError,D.MemberPage(html(next_page=2).replace('/app.php/member/member?page=2',link)).read,'1030',1)
 def test_duplicates_missing_ids_and_login_page_fail_closed(self):
  self.assertRaises(D.SnapshotError,D.MemberPage(html(('100','100'),2)).read,'1030',1)
  self.assertRaises(D.NeedsLogin,D.MemberPage('<html>login</html>').read,'1030',1)

class CheckpointTests(unittest.TestCase):
 def setUp(self):
  self.temp=tempfile.TemporaryDirectory();self.path=Path(self.temp.name)/'progress.sqlite3';self.c=D.Checkpoints(self.path)
 def tearDown(self):self.c.db.close();self.temp.cleanup()
 def test_page_resume_survives_restart_without_advance_before_receipts(self):
  run=self.c.window('1030',START,END,2)
  self.assertEqual(run['page'],1);self.assertFalse(self.c.status()['watermarks'])
  self.c.commit_page(run,{'ids':['1','2'],'total':3,'next':2});self.c.db.close();self.c=D.Checkpoints(self.path)
  run=self.c.window('1030',START,END,2);self.assertEqual(run['page'],2)
  self.c.commit_page(run,{'ids':['3'],'total':3,'next':None});self.assertIsNone(self.c.window('1030',START,END,2))
 def test_mismatched_total_resets_pages_but_not_watermark(self):
  run=self.c.window('1030',START,END,2);self.c.commit_page(run,{'ids':['1'],'total':2,'next':2})
  run=self.c.window('1030',START,END,2)
  self.assertRaises(D.SnapshotError,self.c.commit_page,run,{'ids':['2'],'total':3,'next':None})
  self.assertFalse(self.c.status()['watermarks']);self.assertEqual(self.c.window('1030',START,END,2)['page'],1)
 def test_missing_last_page_rows_do_not_mark_complete(self):
  run=self.c.window('1030',START,END,2)
  self.assertRaises(D.SnapshotError,self.c.commit_page,run,{'ids':['1'],'total':2,'next':None})
  self.assertFalse(self.c.status()['watermarks'])
 def test_overlap_next_day_and_skipped_days_are_not_lost(self):
  run=self.c.window('1030',START,END,2);self.c.commit_page(run,{'ids':[],'total':0,'next':None})
  later=D.iso('2026-12-15T00:00:00+08:00');run=self.c.window('1030',START,later,2)
  self.assertEqual(D.iso(run['start']),D.iso('2026-12-09T00:00:00+08:00'));self.assertEqual(D.iso(run['until']),later)
 def test_history_seed_caches_only_prebaseline_members_and_never_advances(self):
  path=Path(self.temp.name)/'seed.jsonl.gz'
  with gzip.open(path,'wt',encoding='utf-8') as f:
   for member,created in [('100','2020-01-01T00:00:00+08:00'),('101','2026-12-01T00:00:00+08:00')]:f.write(json.dumps({'shop':'1030','member':member,'createdAt':created,'firstCardAt':created})+'\n')
  self.assertEqual(self.c.seed(path,START,{'1030'}),1);self.assertEqual(self.c.seed(path,START,{'1030'}),0)
  self.assertFalse(self.c.status()['watermarks']);self.assertEqual(self.c.status()['cachedProfiles'],1)
 def test_compact_seed_is_a_cutoff_proof_not_fake_source_timestamps(self):
  path=Path(self.temp.name)/'seed2.json.gz'
  with gzip.open(path,'wt',encoding='utf-8') as f:json.dump({'schema':2,'before':START.isoformat(),'stores':{'1030':[100,101]}},f)
  self.assertEqual(self.c.seed(path,START,{'1030'}),2)
  self.assertTrue(self.c.historical_before('1030','100',START));self.assertFalse(self.c.historical_before('1030','100',D.iso('2026-11-09T00:00:00+08:00')))
  self.assertEqual(self.c.status()['cachedProfiles'],0);self.assertFalse(self.c.status()['watermarks'])

class ExecutionTests(unittest.IsolatedAsyncioTestCase):
 async def test_api_failure_does_not_advance_page_and_profile_cache_can_resume(self):
  with tempfile.TemporaryDirectory() as tmp:
   c=D.Checkpoints(Path(tmp)/'state.sqlite3')
   q=AsyncMock();q.read.side_effect=[{'ids':['100'],'total':1,'next':None},profile()]
   config={'stores':{'1030':{'storeId':'yuyao'}}};settings={'since':START.isoformat()}
   with patch.object(D,'api',side_effect=RuntimeError('network')):
    with self.assertRaises(RuntimeError):await D.collect_pages(config,settings,c,1,600,q)
   self.assertEqual(c.status()['pendingWindows'][0]['page'],1);self.assertEqual(c.status()['cachedProfiles'],1)
   q.read.side_effect=[{'ids':['100'],'total':1,'next':None}]
   with patch.object(D,'api',return_value={'processed':1,'counts':{'CREATED':1}}):await D.collect_pages(config,settings,c,1,600,q)
   self.assertTrue(c.status()['watermarks']);c.db.close()
 async def test_already_complete_day_does_not_open_source_or_sign_in(self):
  with tempfile.TemporaryDirectory() as tmp:
   c=D.Checkpoints(Path(tmp)/'state.sqlite3');end=D.datetime.now(D.CN).replace(hour=0,minute=0,second=0,microsecond=0)
   run=c.window('1030',START,end,2);c.commit_page(run,{'ids':[],'total':0,'next':None})
   with patch.object(D,'DiscoveryQuery') as query:await D.run({'stores':{'1030':{'storeId':'yuyao'}}},{'since':START.isoformat()},c,1,600);query.assert_not_called()
   c.db.close()

if __name__=='__main__':unittest.main()
