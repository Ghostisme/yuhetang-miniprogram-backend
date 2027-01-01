"""Isolated sync worker contract tests; no source website or customer messages."""
import asyncio
from copy import deepcopy
import importlib.util
import io
import json
from pathlib import Path
import sys
import threading
import tempfile
from http.server import BaseHTTPRequestHandler, HTTPServer
import unittest
from unittest.mock import patch, AsyncMock
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('ku52_sync_worker', ROOT / 'deploy/ku52-sync/worker.py')
W = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(W)
STORES = {'1': {'source_name': '测试甲店', 'storeId': 'a'}, '2': {'source_name': '测试乙店', 'storeId': 'b'}}
PHONE = '13900006101'


def source():
    return dict(memberId='10', profile={'id': 10, 'mobile': PHONE, 'money': '75.51'},
        summary={'store_card_count': 2}, cards=[
            {'id': 11, 'number': 'CARD-A', 'user_name': '测试甲店', 'money': '60.18', 'discount': 70, 'name': '七折卡'},
            {'id': 12, 'number': 'CARD-B', 'user_name': '测试乙店', 'money': '15.33', 'discount': 50, 'name': '五折卡'}],
        orders=[{'order_id': 20, 'order_number': 'ORDER-A', 'user_name': '测试乙店',
            'finish_at': '2026-11-10 10:20:00', 'total_fee': '8.50', 'status_str': '正常',
            'consume_list': [{'project_name': '测试养护'}]}])


class SnapshotTests(unittest.TestCase):
    def test_multi_branch_cards_are_integer_fen_and_history_not_claimed_complete(self):
        result = W.snapshot(PHONE, [source()], STORES)
        self.assertEqual(result['sourceTotalFen'], 7551)
        self.assertEqual([row['balanceFen'] for row in result['cards']], [6018, 1533])
        self.assertEqual([row['storeId'] for row in result['cards']], ['a', 'b'])
        self.assertEqual(result['orders'][0]['paidFen'], 850)
        self.assertTrue(result['orders'][0]['businessAt'].endswith('+08:00'))
        self.assertFalse(result['historyComplete'])

    def test_bad_amounts_are_not_rounded_or_converted_to_zero(self):
        for value in ('1.001', '-1', 'NaN', 'Infinity', None, '', '10000000'):
            with self.subTest(value=value), self.assertRaises(W.SnapshotError):
                W.money(value)
        self.assertEqual(W.money('0.29'), 29)

    def test_partial_card_response_never_publishes_smaller_balance(self):
        data = source(); data['cards'].append(dict(data['cards'][0], id=13, number='CARD-C'))
        data['summary']['store_card_count'] = 3
        data['profile']['money'] = '135.69'
        data['cards'].pop()
        with self.assertRaisesRegex(W.SnapshotError, 'INCOMPLETE'):
            W.snapshot(PHONE, [data], STORES)
        data['summary']['store_card_count'] = 2
        with self.assertRaisesRegex(W.SnapshotError, 'TOTAL_MISMATCH'):
            W.snapshot(PHONE, [data], STORES)

    def test_single_card_still_uses_verified_profile_total_when_card_balance_is_stale(self):
        data = source(); data['cards'].pop(); data['summary']['store_card_count'] = 1
        result = W.snapshot(PHONE, [data], STORES)
        self.assertEqual(result['cards'][0]['balanceFen'], 7551)
        self.assertEqual(result['sourceTotalFen'], 7551)

    def test_headquarters_card_with_or_without_source_label_keeps_full_branch_balances(self):
        for mapping in (STORES, {**STORES, '1647': {'source_name': '裕和堂总部', 'storeId': ''}}):
            for location in ({'user_id': 1647}, {'user_name': '裕和堂总部'}, {'user_id': '1647', 'user_name': '裕和堂总部'}):
                with self.subTest(mapping_keys=list(mapping), location=location):
                    data = source()
                    data['profile'].update(user_id=1647, money='200.01')
                    data['summary']['store_card_count'] = 3
                    data['cards'].append({'id': 13, 'number': 'CARD-HQ', 'money': '124.50', **location})
                    del data['cards'][0]['user_name']; data['cards'][0]['user_id'] = 1
                    data['orders'][0]['user_name'] = '裕和堂总部'
                    result = W.snapshot(PHONE, [data], mapping)
                    self.assertEqual(result['state'], 'READY')
                    self.assertEqual(result['sourceTotalFen'], 20001)
                    self.assertEqual([r['storeId'] for r in result['cards']], ['a', 'b', 'ku52:hq'])
                    self.assertEqual(result['orders'][0]['storeId'], 'ku52:hq')

    def test_missing_unknown_or_contradictory_card_scope_never_falls_back_to_profile_headquarters(self):
        for location in ({}, {'user_id': 9999}, {'user_name': '另一个总部'},
                         {'user_id': 1, 'user_name': '裕和堂总部'},
                         {'user_id': 1647, 'user_name': '测试甲店'},
                         {'user_id': 9999, 'user_name': '裕和堂总部'}):
            with self.subTest(location=location):
                data = source(); data['profile']['user_id'] = 1647
                del data['cards'][0]['user_name']; data['cards'][0].update(location)
                with self.assertRaisesRegex(W.SnapshotError, 'SOURCE_STORE_UNMAPPED'):
                    W.snapshot(PHONE, [data], STORES)

    def test_phone_identity_and_store_mapping_must_match_exactly(self):
        data = source(); data['profile']['mobile'] = '139****6101'
        with self.assertRaisesRegex(W.SnapshotError, 'IDENTITY'):
            W.snapshot(PHONE, [data], STORES)
        data = source(); data['cards'][0]['user_name'] = '未映射店'
        with self.assertRaisesRegex(W.SnapshotError, 'UNMAPPED'):
            W.snapshot(PHONE, [data], STORES)

    def test_same_card_seen_through_two_member_entries_not_double_counted(self):
        data = source(); other = deepcopy(data)
        other['memberId'] = other['profile']['id'] = 13
        result = W.snapshot(PHONE, [data, other], STORES)
        self.assertEqual(result['sourceTotalFen'], 7551)
        self.assertEqual(result['cardCount'], 2)
        self.assertEqual(len(result['orders']), 1)

    def test_inconsistent_card_snapshots_are_rejected(self):
        a = source(); b = deepcopy(a)
        b['cards'][0]['money'] = '61.18'; b['profile']['money'] = '76.51'
        with self.assertRaisesRegex(W.SnapshotError, 'CONFLICT'):
            W.snapshot(PHONE, [a, b], STORES)

    def test_changed_order_defers_whole_history_without_blocking_verified_balances(self):
        data=source();changed=deepcopy(data['orders'][0])
        changed.update(order_id=21,status_str='改单');data['orders'].append(changed)
        result=W.snapshot(PHONE,[data],STORES)
        self.assertEqual(result['state'],'READY')
        self.assertEqual(result['sourceTotalFen'],7551)
        self.assertEqual(result['cardCount'],2)
        self.assertEqual(result['orders'],[])
        self.assertFalse(result['ordersComplete'])
        self.assertFalse(result['historyComplete'])
        self.assertEqual(result['historyError'],'SOURCE_ORDER_STATUS_UNKNOWN')
        # Later valid history clears the warning without changing card math.
        data['orders'].pop()
        result=W.snapshot(PHONE,[data],STORES)
        self.assertTrue(result['ordersComplete']);self.assertEqual(result['historyError'],'')
        self.assertEqual(len(result['orders']),1)

    def test_invalid_history_fields_cannot_block_cards_or_be_published_as_valid(self):
        cases=[('total_fee','-1','SOURCE_ORDER_AMOUNT_INVALID'),
               ('finish_at','not-a-date','SOURCE_ORDER_INVALID'),
               ('user_name','未知门店','SOURCE_STORE_UNMAPPED'),
               ('consume_list',[],'SOURCE_PROJECT_MISSING'),
               ('order_number','','SOURCE_ORDER_INVALID')]
        for key,value,code in cases:
            with self.subTest(key=key):
                data=source();data['orders'][0][key]=value
                result=W.snapshot(PHONE,[data],STORES)
                self.assertEqual(result['sourceTotalFen'],7551)
                self.assertEqual(result['historyError'],code)
                self.assertEqual(result['orders'],[])

    def test_invalid_cards_still_fail_even_when_history_would_be_deferred(self):
        data=source();data['orders'][0]['status_str']='改单'
        data['cards'][0]['money']='-1'
        with self.assertRaisesRegex(W.SnapshotError,'AMOUNT_INVALID'):
            W.snapshot(PHONE,[data],STORES)

    def test_duplicate_headquarters_receipts_only_defer_history(self):
        data = source()
        data['orders'][0]['user_name'] = '裕和堂总部'
        data['orders'].append(dict(data['orders'][0], order_id=21))
        result = W.snapshot(PHONE, [data], STORES)
        self.assertEqual(result['state'], 'READY')
        self.assertEqual(result['sourceTotalFen'], 7551)
        self.assertEqual(result['historyError'], 'SOURCE_ORDER_CONFLICT')
        self.assertFalse(result['ordersComplete'])
        self.assertEqual(result['orders'], [])

    def test_known_non_normal_statuses_remain_explicit_not_normalized_to_paid(self):
        for raw,expected in [('已撤销','VOIDED'),('已作废','VOIDED'),('已退款','REVERSED')]:
            with self.subTest(status=raw):
                data=source();data['orders'][0]['status_str']=raw
                result=W.snapshot(PHONE,[data],STORES)
                self.assertTrue(result['ordersComplete'])
                self.assertEqual(result['orders'][0]['status'],expected)

    def test_error_diagnostics_never_echo_arbitrary_exception_messages(self):
        for exc in (W.SnapshotError('https://private.invalid?token=secret'),RuntimeError(PHONE)):
            with self.subTest(error=type(exc).__name__),patch('sys.stdout',new_callable=io.StringIO) as out:
                self.assertEqual(W.failed(exc)['errorCode'],'UNEXPECTED_ERROR')
                self.assertNotIn('secret',out.getvalue());self.assertNotIn(PHONE,out.getvalue())

    def test_unmatched_customer_has_no_invented_zero_balance(self):
        self.assertEqual(W.snapshot(PHONE, [], STORES), {'state': 'NO_MATCH'})

    def test_api_posts_fixed_length_and_keeps_sync_key_in_header(self):
        seen = []
        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                seen.append((self.path, dict(self.headers), json.loads(self.rfile.read(int(self.headers['Content-Length'])))))
                self.send_response(200); self.send_header('Content-Type', 'application/json'); self.end_headers()
                self.wfile.write(b'{"job":{}}')
            def log_message(self, *args): pass
        server = HTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        try:
            W.api({'api': 'http://127.0.0.1:' + str(server.server_port), 'token': 'x' * 48}, 'claim', {})
        finally:
            server.shutdown(); thread.join(); server.server_close()
        path, headers, body = seen[0]
        self.assertEqual(path, '/api/internal/ku52-sync/claim')
        self.assertEqual(headers['X-Yht-Sync-Key'], 'x' * 48)
        self.assertNotIn('Transfer-Encoding', headers)
        self.assertEqual(body, {})

    def test_sync_key_is_not_sent_to_unsafe_origins(self):
        for origin in ('http://example.com', 'https://example.com/path', 'https://user:pw@example.com', 'https://example.com?key=1'):
            with self.subTest(origin=origin), self.assertRaises(W.SnapshotError):
                W.api({'api': origin, 'token': 'x' * 48}, 'claim', {})

    def test_expired_source_login_only_marks_failure_preserving_previous_snapshot(self):
        requests = []
        def fake_api(config, endpoint, body):
            requests.append((endpoint, body))
            return {'job': {'customerProfileId': 'test-customer', 'leaseToken': 'lease', 'phone': PHONE}} if endpoint == 'claim' else {'state': body['state']}
        query = AsyncMock()
        with patch.object(W, 'MemberQuery', return_value=query), \
             patch.object(W, 'api', side_effect=fake_api), patch.object(W, 'collect', new=AsyncMock(side_effect=W.NeedsLogin())):
            asyncio.run(W.run({}, 2))
        self.assertEqual(len(requests), 2)
        self.assertEqual(requests[1], ('complete', {'customerProfileId': 'test-customer', 'leaseToken': 'lease', 'state': 'LOGIN_REQUIRED', 'errorCode': 'UNEXPECTED_ERROR'}))

    def test_batch_budget_defers_remaining_jobs_without_claiming_them(self):
        requests = []
        def fake_api(config, endpoint, body):
            requests.append(endpoint)
            return {'job': {'customerProfileId': 'test-customer', 'leaseToken': 'lease', 'phone': PHONE}} if endpoint == 'claim' else {'state': 'READY'}
        with patch.object(W, 'MemberQuery', return_value=AsyncMock()), \
             patch.object(W, 'api', side_effect=fake_api), patch.object(W, 'collect', new=AsyncMock(return_value={'state': 'READY'})), \
             patch.object(W, 'monotonic', side_effect=[0, 1, 1, 2, 601]):
            asyncio.run(W.run({}, 10, 600))
        self.assertEqual(requests, ['claim', 'complete'])


class FastMemberQueryTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        # These tests isolate the existing identity/card/recent-order contract.
        # Historical report reads are covered independently below.
        history = patch.object(W.MemberQuery, 'historical_orders', new=AsyncMock(return_value=([], '')))
        self.history = history.start()
        self.addCleanup(history.stop)

    async def test_unavailable_orders_only_defers_history_but_access_limits_still_stop(self):
        item=source()
        for exception,expected in [(W.SnapshotError('SOURCE_HTTP_ERROR'),'SOURCE_HTTP_ERROR'),
                                   (RuntimeError('private request URL'),'SOURCE_ORDERS_UNAVAILABLE'),
                                   (TimeoutError(),'SOURCE_TIMEOUT')]:
            query=W.MemberQuery({'stores':STORES})
            query.request=AsyncMock(side_effect=[[{'id':'10','user_id':'1'}],item['profile'],item['summary'],item['cards'],exception])
            result=await query.collect(PHONE)
            self.assertEqual(result['sourceTotalFen'],7551)
            self.assertEqual(result['historyError'],expected)
            self.assertFalse(result['ordersComplete'])
        for exception in (W.NeedsLogin('SOURCE_LOGIN_REQUIRED'),W.AccessStopped('SOURCE_ACCESS_STOPPED')):
            query=W.MemberQuery({'stores':STORES})
            query.request=AsyncMock(side_effect=[[{'id':'10','user_id':'1'}],item['profile'],item['summary'],item['cards'],exception])
            with self.assertRaises(type(exception)):
                await query.collect(PHONE)

    async def test_member_validation_failure_does_not_starve_next_customer(self):
        jobs=[{'customerProfileId':'a','leaseToken':'a','phone':PHONE},
              {'customerProfileId':'b','leaseToken':'b','phone':PHONE},{}]
        completed=[]
        def fake_api(config,endpoint,body):
            if endpoint=='claim':return {'job':jobs.pop(0)}
            completed.append(body);return {'state':body['state']}
        with patch.object(W,'MemberQuery',return_value=AsyncMock()),patch.object(W,'api',side_effect=fake_api), \
             patch.object(W,'collect',new=AsyncMock(side_effect=[W.SnapshotError('SOURCE_TOTAL_MISMATCH'),{'state':'READY'}])):
            await W.run({},3)
        self.assertEqual([item['state'] for item in completed],['ERROR','READY'])
        self.assertEqual(completed[0]['errorCode'],'SOURCE_TOTAL_MISMATCH')

    async def test_exact_top_member_query_endpoints_no_browser_or_unused_reads(self):
        item = source()
        query = W.MemberQuery({'stores': STORES})
        data = {'find': [{'id': '10', 'user_id': '1'}, {'id': '10', 'user_id': '1'}],
                'profile': item['profile'], 'summary': item['summary'], 'cards': item['cards'], 'orders': item['orders']}
        query.request = AsyncMock(side_effect=lambda kind, params: deepcopy(data[kind]))
        result = await query.collect(PHONE)
        self.assertEqual(result['sourceTotalFen'], 7551)
        calls = [(call.args[0], call.args[1]) for call in query.request.call_args_list]
        self.assertEqual(calls, [('find', {'mobile': PHONE}), ('profile', {'id': '10'}),
            ('summary', {'id': '10'}), ('cards', {'member_id': '10', 'type': '10'}), ('orders', {'id': '10'})])
        self.assertFalse(result['historyComplete'])

    async def test_identity_mismatch_stops_before_card_or_order_reads(self):
        query = W.MemberQuery({'stores': STORES})
        query.request = AsyncMock(side_effect=[[{'id': '10', 'user_id': '1'}], {'id': '11', 'mobile': PHONE}])
        with self.assertRaisesRegex(W.SnapshotError, 'IDENTITY_MISMATCH'):
            await query.collect(PHONE)
        self.assertEqual(query.request.await_count, 2)

    async def test_fuzzy_marked_candidates_cannot_block_an_exact_phone_member(self):
        for marked_first in (True, False):
            item=source();query=W.MemberQuery({'stores':STORES})
            matches=[{'id':'11','user_id':'1'},{'id':'10','user_id':'1'}]
            if not marked_first:matches.reverse()
            def reply(kind,params):
                if kind=='find':return deepcopy(matches)
                if kind=='profile' and params['id']=='11':return {'id':11,'mobile':PHONE+'!','money':'999.00'}
                self.assertNotIn('11',[str(v) for v in params.values()],'No card/history reads for an unverified candidate')
                return deepcopy(item[kind])
            query.request=AsyncMock(side_effect=reply)
            with self.subTest(marked_first=marked_first):
                result=await query.collect(PHONE)
                self.assertEqual(result['state'],'READY');self.assertEqual(result['cardCount'],2)
                self.assertEqual(result['sourceTotalFen'],7551)
                self.assertEqual([c['sourceKey'] for c in result['cards']],['ku52-card:11','ku52-card:12'])
                self.assertEqual(query.request.await_count,6)

    async def test_other_full_phone_search_candidates_are_never_imported(self):
        item=source();query=W.MemberQuery({'stores':STORES})
        query.request=AsyncMock(side_effect=[
            [{'id':'11','user_id':'1'},{'id':'10','user_id':'1'}],
            {'id':11,'mobile':'13900006102','money':'999.00'},
            item['profile'],item['summary'],item['cards'],item['orders']])
        result=await query.collect(PHONE)
        self.assertEqual(result['sourceTotalFen'],7551)
        self.assertEqual([(c.args[0],c.args[1]) for c in query.request.call_args_list if c.args[0] in ('cards','orders')],
                         [('cards',{'member_id':'10','type':'10'}),('orders',{'id':'10'})])

    async def test_all_nonexact_candidates_preserve_identity_error_not_empty_success(self):
        for mobile in (PHONE+'!',PHONE+'！','139****6101','13900006102',''):
            query=W.MemberQuery({'stores':STORES})
            query.request=AsyncMock(side_effect=[[{'id':'11','user_id':'1'}],{'id':11,'mobile':mobile}])
            with self.subTest(mobile=mobile),self.assertRaisesRegex(W.SnapshotError,'SOURCE_IDENTITY_MISMATCH'):
                await query.collect(PHONE)
            self.assertEqual(query.request.await_count,2)

    async def test_no_matches_returns_no_match_not_zero(self):
        query = W.MemberQuery({'stores': STORES}); query.request = AsyncMock(return_value=[])
        self.assertEqual(await query.collect(PHONE), {'state': 'NO_MATCH'})
        self.assertEqual(query.request.await_count, 1)

    async def test_zero_cards_still_reads_orders_and_verifies_profile_total(self):
        query = W.MemberQuery({'stores': STORES})
        data = [[{'id': '10', 'user_id': '1'}], {'id': '10', 'mobile': PHONE, 'money': '0.00'},
                {'store_card_count': 0}, []]
        query.request = AsyncMock(side_effect=data)
        result = await query.collect(PHONE)
        self.assertEqual(result['cards'], [])
        self.assertEqual([call.args[0] for call in query.request.call_args_list], ['find', 'profile', 'summary', 'orders'])

    async def test_corrupt_or_oversize_find_response_is_rejected(self):
        for found in ({}, [{}], [{'id': 'bad', 'user_id': '1'}], [{}] * 11):
            query = W.MemberQuery({'stores': STORES}); query.request = AsyncMock(return_value=found)
            with self.subTest(found=found), self.assertRaises(W.SnapshotError):
                await query.collect(PHONE)
            self.assertEqual(query.request.await_count, 1)

    async def test_invalid_card_count_never_becomes_zero(self):
        for count in (None, '2', -1, 201, True):
            query = W.MemberQuery({'stores': STORES})
            query.request = AsyncMock(side_effect=[[{'id': '10', 'user_id': '1'}], source()['profile'], {'store_card_count': count}])
            with self.subTest(count=count), self.assertRaisesRegex(W.SnapshotError, 'INCOMPLETE'):
                await query.collect(PHONE)

    async def test_allowlist_and_response_disposal_no_cross_origin_redirects(self):
        query = W.MemberQuery({}); query.token = 'fixture-token'
        response = SimpleNamespace(status=200, headers={}, body=AsyncMock(return_value=b'{"status":true,"data":[],"api":"/member-api/member/find"}'), dispose=AsyncMock())
        query.context = SimpleNamespace(get=AsyncMock(return_value=response))
        self.assertEqual(await query.request('find', {'mobile': PHONE}), [])
        call = query.context.get.call_args
        self.assertEqual(call.args, ('https://www.ku52.cn/app.php/member-api/member/find',))
        self.assertEqual(call.kwargs['max_redirects'], 0)
        self.assertEqual(call.kwargs['params'], {'mobile': PHONE, 'employee-token': 'fixture-token'})
        response.dispose.assert_awaited_once()
        for kind, params in [('write', {}), ('cards', {'member_id': '10', 'type': '20'}),
                             ('find', {'mobile': PHONE, 'url': 'https://other.invalid'})]:
            with self.subTest(kind=kind), self.assertRaises(W.SnapshotError):
                await query.request(kind, params)
        self.assertEqual(query.context.get.await_count, 1)

    async def test_expired_login_limits_and_bad_response_never_publish_snapshot(self):
        cases = [(401, {}, b'', W.NeedsLogin), (403, {}, b'', W.AccessStopped),
                 (429, {}, b'', W.AccessStopped), (503, {}, b'', W.AccessStopped),
                 (302, {'location': '/v2/login2.html'}, b'', W.NeedsLogin),
                 (302, {'location': 'https://other.invalid'}, b'', W.AccessStopped),
                 (200, {}, b'{"status":false,"data":"INVALID_TOKEN"}', W.NeedsLogin),
                 (200, {}, b'<html>login</html>', W.NeedsLogin),
                 (200, {}, b'{"status":true,"api":"/wrong","data":[]}', W.SnapshotError),
                 (200, {}, b'{"status":false,"data":"unknown"}', W.AccessStopped),
                 (200, {}, b'[]', W.SnapshotError)]
        for status, headers, body, error in cases:
            query = W.MemberQuery({}); query.token = 'fixture'
            response = SimpleNamespace(status=status, headers=headers, body=AsyncMock(return_value=body), dispose=AsyncMock())
            query.context = SimpleNamespace(get=AsyncMock(return_value=response))
            with self.subTest(status=status,body=body), self.assertRaises(error):
                await query.request('find', {'mobile': PHONE})
            response.dispose.assert_awaited_once()

    async def test_official_no_member_response_is_not_a_login_failure(self):
        query = W.MemberQuery({}); query.token = 'fixture'
        response = SimpleNamespace(status=200, headers={},
            body=AsyncMock(return_value=json.dumps({'status': False, 'data': '无对应会员'}).encode()), dispose=AsyncMock())
        query.context = SimpleNamespace(get=AsyncMock(return_value=response))
        self.assertEqual(await query.request('find', {'mobile': PHONE}), [])

    async def test_batch_reuses_one_context_and_idle_does_not_load_playwright(self):
        jobs = [{'customerProfileId': 'a', 'leaseToken': 'a', 'phone': PHONE},
                {'customerProfileId': 'b', 'leaseToken': 'b', 'phone': PHONE}, {}]
        def fake_api(config, endpoint, body):
            return {'job': jobs.pop(0)} if endpoint == 'claim' else {'state': body['state']}
        context = AsyncMock(); context.__aenter__.return_value = context
        with patch.object(W, 'MemberQuery', return_value=context) as constructor, \
             patch.object(W, 'api', side_effect=fake_api), \
             patch.object(W, 'collect', new=AsyncMock(return_value={'state': 'READY'})) as collect:
            await W.run({}, 3)
        constructor.assert_called_once();context.__aenter__.assert_awaited_once();context.__aexit__.assert_awaited_once()
        self.assertTrue(all(call.args[2] is context for call in collect.call_args_list))
        with patch.object(W, 'api', return_value={'job': {}}), patch.object(W, 'MemberQuery') as constructor:
            await W.run({}, 3)
        constructor.assert_not_called()

    async def test_session_filters_other_sites_reuses_cookies_without_overwriting_file(self):
        cookies = [{'name': 'employee-token', 'value': 'fixture-only', 'domain': '.ku52.cn', 'path': '/', 'expires': -1},
                   {'name': 'secret', 'value': 'never-load', 'domain': '.other.invalid', 'path': '/'}]
        context = SimpleNamespace(dispose=AsyncMock())
        runtime = SimpleNamespace(request=SimpleNamespace(new_context=AsyncMock(return_value=context)), stop=AsyncMock())
        starter = SimpleNamespace(start=AsyncMock(return_value=runtime))
        module = SimpleNamespace(async_playwright=lambda: starter)
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary)/'state.json'; path.write_text(json.dumps({'cookies': cookies}),encoding='utf-8')
            before = path.read_bytes()
            with patch.dict(sys.modules, {'playwright.async_api': module}):
                async with W.MemberQuery({'state': str(path)}) as query:
                    self.assertIs(query.context, context)
                self.assertEqual(path.read_bytes(), before)
            loaded = runtime.request.new_context.call_args.kwargs['storage_state']
            self.assertEqual(loaded['cookies'], cookies[:1]);self.assertEqual(loaded['origins'], [])
        context.dispose.assert_awaited_once();runtime.stop.assert_awaited_once()


def history_row(card='CARD-A', oid='21', amount='8.50', **changes):
    row = dict(member_id=10, card_number=card, type=30, order_id=oid, order_number='HIST-'+oid,
               user_id=1, user_name='测试甲店', money='-'+amount, before_money='20.00',
               after_money=str(W.Decimal('20.00')-W.Decimal(amount)), updated_at=1494243742)
    return {**row, **changes}


def history_detail(oid='21', amount='8.50', **changes):
    return {**dict(order_id=oid, order_number='HIST-'+oid, status=10, total_fee=amount,
                   finish_at='2017-05-08 19:42:22', consume_list=[{'project_str':'[123][测试历史养护]'}],
                   payment_list=[{'title_str':'(测试 139****6101)会员卡CARD-A', 'money':amount}]), **changes}


def report(rows, count=None):
    return {'page':{'itemCount':len(rows) if count is None else count}, 'data':rows}


class HistoricalOrdersTests(unittest.IsolatedAsyncioTestCase):
    def query(self, reports, details=None):
        query = W.MemberQuery({'stores':STORES})
        async def reply(kind, params):
            if kind == 'history':
                value = reports.get(params['card_number'], report([]))
            elif kind == 'orderDetail':
                value = (details or {}).get(params['order_id'], history_detail(params['order_id']))
            else:
                self.fail('Unexpected source endpoint: '+kind)
            if isinstance(value, Exception):
                raise value
            return deepcopy(value)
        query.request = AsyncMock(side_effect=reply)
        return query

    async def collect(self, query):
        return await query.historical_orders(PHONE, '10', '1', source()['cards'], [])

    async def test_real_report_and_detail_produce_own_payment_and_actual_consuming_store(self):
        query = self.query({'CARD-A':report([history_row()])})
        orders, warning = await self.collect(query)
        self.assertEqual(warning, '')
        data = source();data.update(orders=[],historyOrders=orders,historyAttempted=True)
        result = W.snapshot(PHONE,[data],STORES)
        self.assertEqual(result['orders'][0]['paidFen'],850)
        self.assertEqual(result['orders'][0]['projectName'],'测试历史养护')
        self.assertEqual(result['orders'][0]['storeId'],'a')
        self.assertTrue(result['orders'][0]['businessAt'].startswith('2017-05-08'))
        self.assertFalse(result['historyComplete'])
        calls=query.request.call_args_list
        self.assertEqual([c.args[0] for c in calls],['history','history','orderDetail'])
        self.assertEqual(calls[0].args[1]['type'],'30')
        self.assertEqual(calls[0].args[1]['card_number'],'CARD-A')
        self.assertEqual(calls[0].args[1]['mobile'],PHONE)
        self.assertEqual(json.loads(calls[0].args[1]['user_ids']),[1,2])
        self.assertEqual(calls[2].args[1],{'order_id':'21','user_id':'1','traceTenant':'1'})

    async def test_broken_card_is_isolated_but_auth_and_access_stop_entire_collection(self):
        query=self.query({'CARD-A':report([history_row()]),'CARD-B':W.SnapshotError('SOURCE_ORDER_INVALID')})
        orders,warning=await self.collect(query)
        self.assertEqual(len(orders),1);self.assertEqual(warning,'SOURCE_ORDER_INVALID')
        data=source();data.update(orders=[],historyOrders=orders,historyAttempted=True,historyError=warning)
        result=W.snapshot(PHONE,[data],STORES)
        self.assertTrue(result['ordersPartial']);self.assertFalse(result['ordersComplete'])
        self.assertEqual(result['sourceTotalFen'],7551)
        for exc in (W.NeedsLogin(),W.AccessStopped()):
            for endpoint in ('history','orderDetail'):
                query=self.query({'CARD-A':exc if endpoint=='history' else report([history_row()])}, {'21':exc})
                with self.subTest(error=type(exc).__name__,endpoint=endpoint),self.assertRaises(type(exc)):
                    await self.collect(query)

    async def test_fuzzy_member_and_card_rows_never_authorize_detail_reads(self):
        query=self.query({'CARD-A':report([history_row(member_id=11,money='invalid'),history_row(card='OTHER',money='invalid')])})
        orders,warning=await self.collect(query)
        self.assertEqual((orders,warning),([],''))
        self.assertEqual([c.args[0] for c in query.request.call_args_list],['history','history'])

    async def test_mixed_ticket_uses_own_card_debit_not_whole_ticket_total(self):
        detail=history_detail(total_fee='20.00')
        detail['payment_list'].append({'title_str':'另一人的会员卡OTHER','money':'11.50'})
        query=self.query({'CARD-A':report([history_row()])},{'21':detail})
        orders,warning=await self.collect(query)
        self.assertEqual(warning,'');self.assertEqual(W.money(orders[0]['total_fee']),850)

    async def test_two_owned_cards_on_same_ticket_are_combined_once_and_cross_checked(self):
        detail=history_detail(total_fee='13.50')
        detail['payment_list'].append({'title_str':'会员卡CARD-B','money':'5.00'})
        reports={'CARD-A':report([history_row()]),'CARD-B':report([history_row('CARD-B',amount='5.00')])}
        query=self.query(reports,{'21':detail})
        orders,warning=await self.collect(query)
        self.assertEqual(warning,'');self.assertEqual(len(orders),1)
        self.assertEqual(W.money(orders[0]['total_fee']),1350)
        reports['CARD-B']=W.SnapshotError('SOURCE_HTTP_ERROR')
        orders,warning=await self.collect(self.query(reports,{'21':detail}))
        self.assertEqual(orders,[]);self.assertEqual(warning,'SOURCE_HTTP_ERROR')

    async def test_invalid_order_does_not_hide_independent_verified_order(self):
        cases=[({'status':20},'SOURCE_ORDER_STATUS_UNKNOWN'),
               ({'order_number':'WRONG'},'SOURCE_ORDER_CONFLICT'),
               ({'consume_list':[{'project_str':'unverified'}]},'SOURCE_PROJECT_MISSING'),
               ({'total_fee':'8.00'},'SOURCE_ORDER_AMOUNT_INVALID'),
               ({'payment_list':[]},'SOURCE_ORDER_AMOUNT_INVALID')]
        for changes,code in cases:
            query=self.query({'CARD-A':report([history_row(),history_row(oid='22')])},
                             {'21':history_detail(**changes),'22':history_detail('22')})
            orders,warning=await self.collect(query)
            with self.subTest(changes=changes):
                self.assertEqual([r['order_id'] for r in orders],['22'])
                self.assertEqual(warning,code)

    async def test_reconciliation_duplicate_and_truncation_never_claim_complete_history(self):
        for rows in ([history_row(after_money='0.00')],[history_row(),history_row()]):
            query=self.query({'CARD-A':report(rows)})
            orders,warning=await self.collect(query)
            self.assertEqual(orders,[]);self.assertTrue(warning)
        query=self.query({'CARD-A':report([history_row()],count=21)})
        orders,warning=await self.collect(query)
        self.assertEqual(len(orders),1);self.assertEqual(warning,'SOURCE_COLLECTION_LIMIT')
        self.assertTrue(all(c.args[1]['page']=='1' for c in query.request.call_args_list if c.args[0]=='history'))

    async def test_recent_orders_are_not_duplicated_and_collection_has_time_budget(self):
        query=self.query({'CARD-A':report([history_row()])})
        orders,warning=await query.historical_orders(PHONE,'10','1',source()['cards'],[{'order_id':'21'}])
        self.assertEqual((orders,warning),([],''));self.assertEqual(query.request.await_count,2)
        query=self.query({})
        with patch.object(W,'monotonic',side_effect=[0,181]):
            orders,warning=await self.collect(query)
        self.assertEqual((orders,warning),([],'SOURCE_TIMEOUT'));query.request.assert_not_awaited()

    async def test_only_known_old_report_defect_is_isolated_at_request_boundary(self):
        code=r'Undefined property: AppBundle\Entity\Order::number'
        for kind,params,body,expected in [
            ('history',dict(mobile=PHONE,card_number='CARD-A',type='30',start_time='2000-01-01 00:00:00',
                            end_time='2027-01-01 23:59:59',page='1',limit='20',user_ids='[1,2]',traceTenant='1'),
             {'status':False,'code':code,'data':code},W.SnapshotError),
            ('find',{'mobile':PHONE},{'status':False,'code':code,'data':code},W.AccessStopped)]:
            query=W.MemberQuery({});query.token='fixture'
            response=SimpleNamespace(status=200,headers={},body=AsyncMock(return_value=json.dumps(body).encode()),dispose=AsyncMock())
            query.context=SimpleNamespace(get=AsyncMock(return_value=response))
            with self.subTest(kind=kind),self.assertRaises(expected):
                await query.request(kind,params)
            response.dispose.assert_awaited_once()

    async def test_invalid_cards_fail_before_historical_report_reads(self):
        item=source();item['cards'][0]['money']='-1'
        query=W.MemberQuery({'stores':STORES})
        query.request=AsyncMock(side_effect=[[{'id':'10','user_id':'1'}],item['profile'],item['summary'],item['cards'],item['orders']])
        query.historical_orders=AsyncMock()
        with self.assertRaises(W.SnapshotError):
            await query.collect(PHONE)
        query.historical_orders.assert_not_awaited()


class PartialHistoryTests(unittest.TestCase):
    def test_invalid_row_does_not_hide_valid_recent_and_historical_rows(self):
        data=source();invalid=dict(data['orders'][0],order_id=21,status_str='改单')
        data['orders'].append(invalid);data.update(historyAttempted=True,historyOrders=[])
        result=W.snapshot(PHONE,[data],STORES)
        self.assertEqual(len(result['orders']),1)
        self.assertTrue(result['ordersPartial']);self.assertFalse(result['ordersComplete'])
        self.assertEqual(result['historyError'],'SOURCE_ORDER_STATUS_UNKNOWN')

    def test_conflicting_receipts_are_all_quarantined_not_last_write_wins(self):
        for conflict in ('source-key','receipt'):
            data=source();row=dict(data['orders'][0],total_fee='9.50')
            if conflict=='receipt':row['order_id']=21
            data.update(historyAttempted=True,historyOrders=[row,data['orders'][0]])
            result=W.snapshot(PHONE,[data],STORES)
            with self.subTest(conflict=conflict):
                self.assertEqual(result['orders'],[]);self.assertFalse(result['ordersPartial'])
                self.assertEqual(result['historyError'],'SOURCE_ORDER_CONFLICT')

    def test_invalid_history_container_preserves_verified_recent_rows(self):
        data=source();data.update(historyAttempted=True,historyOrders=None)
        result=W.snapshot(PHONE,[data],STORES)
        self.assertEqual(len(result['orders']),1)
        self.assertTrue(result['ordersPartial']);self.assertEqual(result['historyError'],'SOURCE_ORDERS_INCOMPLETE')


if __name__ == '__main__':
    unittest.main(verbosity=2)
