"""Read normal KU52 member screens into the reservation read model.

No source balance writes. No dates from customer filters. Credentials stay in
the private config/browser session; logs contain counts and states only.
"""
from __future__ import annotations
import argparse
from time import monotonic, time
import asyncio
from contextlib import suppress
from datetime import datetime, timezone, timedelta
from decimal import Decimal, InvalidOperation
import json
import os
from pathlib import Path
import re
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, build_opener, ProxyHandler, HTTPRedirectHandler

CN = timezone(timedelta(hours=8))
HQ_SOURCE_ID = '1647'
HQ_SOURCE_NAME = '裕和堂总部'
HQ_SCOPE = 'ku52:hq'

# Only fixed codes cross the logging/API boundary. Exception messages may contain
# customer details, request URLs or credentials and must never be persisted.
ERROR_CODES = frozenset('''SOURCE_AMOUNT_INVALID SOURCE_STORE_UNMAPPED
SOURCE_IDENTITY_MISMATCH SOURCE_CARDS_INCOMPLETE SOURCE_TOTAL_MISMATCH
SOURCE_CARD_INVALID SOURCE_CARD_CONFLICT SOURCE_COLLECTION_LIMIT
SOURCE_ORDERS_INCOMPLETE SOURCE_ORDER_STATUS_UNKNOWN SOURCE_PROJECT_MISSING
SOURCE_ORDER_CONFLICT SOURCE_ORDER_INVALID SOURCE_ORDER_TIME_INVALID
SOURCE_ORDER_AMOUNT_INVALID SOURCE_ORDERS_UNAVAILABLE SOURCE_PHONE_INVALID
SOURCE_MEMBER_COUNT_INVALID SOURCE_MEMBER_ID_INVALID SOURCE_SESSION_MISSING
SOURCE_SESSION_EXPIRED SOURCE_SESSION_INVALID SOURCE_ENDPOINT_NOT_ALLOWED
SOURCE_CARD_TYPE_NOT_ALLOWED SOURCE_LOGIN_REQUIRED SOURCE_ACCESS_STOPPED
SOURCE_REDIRECT_BLOCKED SOURCE_HTTP_ERROR SOURCE_RESPONSE_TOO_LARGE
SOURCE_RESPONSE_INVALID SOURCE_QUERY_REJECTED SOURCE_RESPONSE_ENDPOINT_MISMATCH
API_ORIGIN_INVALID API_HTTPS_REQUIRED SYNC_TOKEN_INVALID SERVER_LOGIN_PAUSED
SOURCE_TIMEOUT SYNC_PUBLISH_FAILED UNEXPECTED_ERROR'''.split())
MEMBER_ERROR_CODES = frozenset('''SOURCE_AMOUNT_INVALID SOURCE_STORE_UNMAPPED
SOURCE_IDENTITY_MISMATCH SOURCE_CARDS_INCOMPLETE SOURCE_TOTAL_MISMATCH
SOURCE_CARD_INVALID SOURCE_CARD_CONFLICT SOURCE_COLLECTION_LIMIT SOURCE_PHONE_INVALID
SOURCE_MEMBER_COUNT_INVALID SOURCE_MEMBER_ID_INVALID'''.split())


class SnapshotError(RuntimeError):
    pass


class NeedsLogin(RuntimeError):
    pass


class AccessStopped(RuntimeError):
    pass


def error_code(exc):
    if isinstance(exc, (SnapshotError, NeedsLogin, AccessStopped)) and str(exc) in ERROR_CODES:
        return str(exc)
    if isinstance(exc, TimeoutError):
        return 'SOURCE_TIMEOUT'
    return 'UNEXPECTED_ERROR'


def failed(exc, state='ERROR'):
    code = error_code(exc)
    print('COLLECT_FAILED type=' + type(exc).__name__ + ' code=' + code, flush=True)
    return {'state': state, 'errorCode': code}


def money(value):
    try:
        value = Decimal(str(value)) * 100
        if not value.is_finite() or value != value.to_integral_value() or not 0 <= value <= 999_999_999:
            raise ValueError()
        return int(value)
    except (InvalidOperation, ValueError, TypeError):
        raise SnapshotError('SOURCE_AMOUNT_INVALID') from None


def store_id(name, stores, source_id=None):
    # Headquarters issues real KU52 cards but is not a reservation store.
    # Use the card/order's own origin, never the member profile's home organization.
    label = '' if name is None else name
    source_id = '' if source_id is None else str(source_id)
    if not source_id and not label:
        raise SnapshotError('SOURCE_STORE_UNMAPPED')
    if source_id == HQ_SOURCE_ID or label == HQ_SOURCE_NAME:
        if source_id not in ('', HQ_SOURCE_ID) or label not in ('', HQ_SOURCE_NAME):
            raise SnapshotError('SOURCE_STORE_UNMAPPED')
        return HQ_SCOPE
    matches = {str(v['storeId']) for key, v in stores.items()
               if key != HQ_SOURCE_ID and v.get('storeId') not in (None, '', HQ_SCOPE)
               and (not source_id or key == source_id)
               and (label == v.get('source_name') or (source_id and label == ''))}
    if len(matches) != 1:
        raise SnapshotError('SOURCE_STORE_UNMAPPED')
    return matches.pop()


def order_snapshot(sources, stores):
    orders, references = {}, {}
    for source in sources:
        if source.get('ordersError'):
            raise SnapshotError(source['ordersError'])
        if not isinstance(source['orders'], list):
            raise SnapshotError('SOURCE_ORDERS_INCOMPLETE')
        for order in source['orders']:
            if not isinstance(order, dict):
                raise SnapshotError('SOURCE_ORDER_INVALID')
            status = {'正常': 'RECORDED', '已撤销': 'VOIDED', '已作废': 'VOIDED', '已退款': 'REVERSED'}.get(order.get('status_str'))
            if not status:
                # In particular, 改单 is not proven equivalent to a normal expense
                # or a refund. Preserve the previous history; never invent meaning.
                raise SnapshotError('SOURCE_ORDER_STATUS_UNKNOWN')
            key = 'ku52-order:' + str(order['order_id'])
            stamp = datetime.fromisoformat(str(order['finish_at']))
            stamp = stamp.replace(tzinfo=CN) if stamp.tzinfo is None else stamp.astimezone(CN)
            if stamp > datetime.now(CN) + timedelta(minutes=5):
                raise SnapshotError('SOURCE_ORDER_TIME_INVALID')
            projects = '、'.join(str(row['project_name']) for row in order['consume_list'] if row.get('project_name'))
            if not projects:
                raise SnapshotError('SOURCE_PROJECT_MISSING')
            reference = str(order['order_number']).strip()
            if not reference or len(reference) > 100 or len(key) > 100:
                raise SnapshotError('SOURCE_ORDER_INVALID')
            try:
                amount = money(order['total_fee'])
            except SnapshotError:
                raise SnapshotError('SOURCE_ORDER_AMOUNT_INVALID') from None
            item = dict(sourceKey=key, storeId=store_id(order.get('user_name'), stores, order.get('user_id')),
                        referenceNo=reference, projectName=projects[:120],
                        paidFen=amount, businessAt=stamp.isoformat(), status=status)
            scope_reference = item['storeId'], reference
            if (key in orders and orders[key] != item) or references.get(scope_reference, key) != key:
                raise SnapshotError('SOURCE_ORDER_CONFLICT')
            orders[key] = item
            references[scope_reference] = key
            if len(orders) > 5000:
                raise SnapshotError('SOURCE_COLLECTION_LIMIT')
    return list(orders.values())


def partial_order_snapshot(sources, stores):
    """Publish only individually verified rows; quarantine conflicting receipts.

    An old broken receipt must not hide unrelated, verifiable consumption. This
    mode is explicit so older collectors retain their all-or-nothing contract.
    """
    orders, references, blocked, blocked_refs = {}, {}, set(), set()
    warning = ''
    for source in sources:
        warning = warning or source.get('ordersError', '') or source.get('historyError', '')
        recent = source.get('orders')
        if not isinstance(recent, list):
            warning = warning or 'SOURCE_ORDERS_INCOMPLETE'
            recent = []
        history = source.get('historyOrders', [])
        if not isinstance(history, list):
            warning = warning or 'SOURCE_ORDERS_INCOMPLETE'
            history = []
        for row in recent + history:
            try:
                item = order_snapshot([{'orders': [row]}], stores)[0]
            except Exception as exc:
                warning = warning or (error_code(exc) if isinstance(exc, SnapshotError) else 'SOURCE_ORDER_INVALID')
                continue
            key = item['sourceKey']
            reference = item['storeId'], item['referenceNo']
            other = references.get(reference, key)
            if key in blocked or reference in blocked_refs:
                continue
            if (key in orders and orders[key] != item) or other != key:
                warning = warning or 'SOURCE_ORDER_CONFLICT'
                for conflict in (key, other):
                    previous = orders.pop(conflict, None)
                    blocked.add(conflict)
                    if previous:
                        blocked_refs.add((previous['storeId'], previous['referenceNo']))
                blocked_refs.add(reference)
                continue
            orders[key], references[reference] = item, key
    if len(orders) > 5000:
        return [], 'SOURCE_COLLECTION_LIMIT'
    return list(orders.values()), warning


def snapshot(phone, sources, stores):
    cards = {}
    if not sources:
        return {'state': 'NO_MATCH'}
    for source in sources:
        profile, summary = source['profile'], source['summary']
        if str(profile.get('mobile', '')).strip() != phone or str(profile.get('id')) != str(source['memberId']):
            raise SnapshotError('SOURCE_IDENTITY_MISMATCH')
        current = source['cards']
        if not isinstance(current, list) or summary.get('store_card_count') != len(current):
            raise SnapshotError('SOURCE_CARDS_INCOMPLETE')
        profile_balance = money(profile.get('money'))
        card_balances = [money(card.get('money')) for card in current]
        cards_balance = sum(card_balances)
        single_card_profile_override = len(current) == 1 and cards_balance != profile_balance
        # KU52's member info balance is the amount shown as the member's account
        # balance. When there is exactly one stored-value card, that aggregate
        # unambiguously belongs to that card; use it if the card endpoint is stale.
        # With multiple cards, there is no safe way to allocate a conflicting
        # aggregate, so reject the snapshot and preserve the last verified data.
        if cards_balance != profile_balance and not single_card_profile_override:
            raise SnapshotError('SOURCE_TOTAL_MISMATCH')
        for index, card in enumerate(current):
            key = 'ku52-card:' + str(card['id'])
            item = dict(sourceKey=key, storeId=store_id(card.get('user_name'), stores, card.get('user_id')),
                        memberNumber=str(source['memberId']), cardNumber=str(card['number']).strip(),
                        label=str(card.get('name') or '储值卡')[:80],
                        balanceFen=profile_balance if single_card_profile_override else card_balances[index],
                        discount=int(card.get('discount', 100)), validity=str(card.get('valid_str') or '')[:100])
            if not item['cardNumber'] or not 0 <= item['discount'] <= 100:
                raise SnapshotError('SOURCE_CARD_INVALID')
            previous = cards.get(key)
            if previous and {k: v for k, v in previous.items() if k != 'memberNumber'} != {k: v for k, v in item.items() if k != 'memberNumber'}:
                raise SnapshotError('SOURCE_CARD_CONFLICT')
            cards.setdefault(key, item)
    if len(cards) > 200:
        raise SnapshotError('SOURCE_COLLECTION_LIMIT')
    history_error = ''
    try:
        if any(source.get('historyAttempted') for source in sources):
            orders, history_error = partial_order_snapshot(sources, stores)
        else:
            orders = order_snapshot(sources, stores)
    except SnapshotError as exc:
        orders, history_error = [], error_code(exc)
    except (KeyError, TypeError, ValueError, AttributeError):
        orders, history_error = [], 'SOURCE_ORDER_INVALID'
    # Bounded source screens are not proof of complete lifetime history. Java
    # retains previous pages even when one source card/receipt cannot be read.
    return dict(state='READY', phone=phone, observedAt=datetime.now(CN).isoformat(),
                cards=list(cards.values()), orders=orders, cardCount=len(cards),
                cardsComplete=True, sourceTotalFen=sum(card['balanceFen'] for card in cards.values()),
                historyComplete=False, ordersComplete=not history_error,
                ordersPartial=bool(history_error and orders), historyError=history_error)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def api(config, endpoint, body):
    origin = config['api'].rstrip('/')
    parsed = urlsplit(origin)
    if parsed.path not in ('', '/') or parsed.query or parsed.fragment or parsed.username or parsed.password:
        raise SnapshotError('API_ORIGIN_INVALID')
    if parsed.scheme != 'https' and not (parsed.scheme == 'http' and parsed.hostname in ('127.0.0.1', 'localhost')):
        raise SnapshotError('API_HTTPS_REQUIRED')
    token = config['token']
    if len(token) < 32 or '\n' in token or '\r' in token:
        raise SnapshotError('SYNC_TOKEN_INVALID')
    request = Request(origin + '/api/internal/ku52-sync/' + endpoint,
                      data=json.dumps(body, ensure_ascii=False).encode('utf-8'),
                      headers={'Content-Type': 'application/json', 'X-YHT-Sync-Key': token}, method='POST')
    # Fixed Content-Length and no cross-origin redirects/proxy credential leaks.
    try:
        with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=30) as response:
            return json.load(response)
    except HTTPError as exc:
        raise SnapshotError('SYNC_API_HTTP_' + str(exc.code)) from None


class MemberQuery:
    """The same read-only GETs used by the counter's top-level 会员查询.

    One API context/connection pool per batch; no browser, page navigation,
    repeated search, unused card categories, recharge history or SQLite copy.
    The allowlist intentionally cannot call any of the source's write APIs.
    """
    BASE = 'https://www.ku52.cn'
    PATHS = {
        'find': ('/app.php/member-api/member/find', {'mobile'}),
        'profile': ('/app.php/member-api/member/info', {'id'}),
        'summary': ('/app.php/member-api/member/sum', {'id'}),
        'cards': ('/app.php/member-api/card', {'member_id', 'type'}),
        'orders': ('/app.php/member-api/member/order', {'id'}),
        'history': ('/app.php/report/member-card', {'mobile', 'card_number', 'type', 'start_time', 'end_time',
                                                 'page', 'limit', 'user_ids', 'traceTenant'}),
        'orderDetail': ('/app.php/report/order/detail', {'order_id', 'user_id', 'traceTenant'}),
    }

    def __init__(self, config):
        self.config, self.context, self.playwright = config, None, None
        self.token, self.last_request = '', 0.0

    async def __aenter__(self):
        from playwright.async_api import async_playwright
        state = Path(self.config['state'])
        if not state.is_file():
            raise NeedsLogin('SOURCE_SESSION_MISSING')
        saved = json.loads(state.read_text(encoding='utf-8-sig'))
        # Never load another site's credentials into the source request context.
        cookies = [cookie for cookie in saved.get('cookies', [])
                   if cookie.get('domain', '').lstrip('.') in ('ku52.cn', 'www.ku52.cn')]
        tokens = {cookie.get('value', '') for cookie in cookies
                  if cookie.get('name') == 'employee-token'
                  and (cookie.get('expires', -1) == -1 or cookie.get('expires', 0) > time())}
        if len(tokens) != 1:
            raise NeedsLogin('SOURCE_SESSION_EXPIRED')
        self.token = tokens.pop()
        if not self.token or len(self.token) > 4096 or any(ord(char) < 33 or ord(char) > 126 for char in self.token):
            raise NeedsLogin('SOURCE_SESSION_INVALID')
        self.playwright = await async_playwright().start()
        try:
            self.context = await self.playwright.request.new_context(
                storage_state={'cookies': cookies, 'origins': []}, timeout=20000,
                extra_http_headers={'Accept': 'application/json', 'X-Requested-With': 'XMLHttpRequest',
                                    'Referer': self.BASE + '/v3/index.html'})
            return self
        except BaseException:
            await self.playwright.stop()
            self.playwright = None
            raise

    async def __aexit__(self, *args):
        try:
            if self.context:
                await self.context.dispose()
        finally:
            if self.playwright:
                await self.playwright.stop()
            self.context, self.playwright, self.token = None, None, ''

    async def request(self, kind, params):
        if kind not in self.PATHS or set(params) != self.PATHS[kind][1]:
            raise SnapshotError('SOURCE_ENDPOINT_NOT_ALLOWED')
        path = self.PATHS[kind][0]
        if kind == 'cards' and str(params['type']) != '10':
            raise SnapshotError('SOURCE_CARD_TYPE_NOT_ALLOWED')
        if kind == 'history' and (str(params['type']) != '30' or str(params['page']) != '1'
                                  or str(params['limit']) != '20'):
            raise SnapshotError('SOURCE_ENDPOINT_NOT_ALLOWED')
        # Sequential, lightly paced requests: do not trade speed for a source burst.
        await asyncio.sleep(max(0, self.last_request + 0.2 - monotonic()))
        self.last_request = monotonic()
        response = await self.context.get(self.BASE + path, params={**params, 'employee-token': self.token},
                                          max_redirects=0)
        try:
            if response.status == 401:
                raise NeedsLogin('SOURCE_LOGIN_REQUIRED')
            if response.status in (403, 429, 503):
                raise AccessStopped('SOURCE_ACCESS_STOPPED')
            if 300 <= response.status < 400:
                if '/login' in response.headers.get('location', '').lower():
                    raise NeedsLogin('SOURCE_LOGIN_REQUIRED')
                raise AccessStopped('SOURCE_REDIRECT_BLOCKED')
            if response.status != 200:
                raise SnapshotError('SOURCE_HTTP_ERROR')
            body = await response.body()
            if len(body) > 8_000_000:
                raise SnapshotError('SOURCE_RESPONSE_TOO_LARGE')
            try:
                payload = json.loads(body)
            except (ValueError, UnicodeError):
                if b'login' in body[:20000].lower():
                    raise NeedsLogin('SOURCE_LOGIN_REQUIRED') from None
                raise SnapshotError('SOURCE_RESPONSE_INVALID') from None
            if not isinstance(payload, dict):
                raise SnapshotError('SOURCE_RESPONSE_INVALID')
            if payload.get('status') is not True:
                if payload.get('data') == 'INVALID_TOKEN':
                    raise NeedsLogin('SOURCE_LOGIN_REQUIRED')
                if kind == 'find' and payload.get('status') is False and payload.get('data') == '无对应会员':
                    return []
                # A known data defect in an old receipt, not an access challenge.
                # Isolate this exact report error only. All access/login/limit
                # failures still stop the collector and preserve previous data.
                if kind == 'history' and payload.get('status') is False and payload.get('code') == r'Undefined property: AppBundle\Entity\Order::number' and payload.get('data') == payload['code']:
                    raise SnapshotError('SOURCE_ORDER_INVALID')
                raise AccessStopped('SOURCE_QUERY_REJECTED')
            if payload.get('api', path.removeprefix('/app.php')) != path.removeprefix('/app.php'):
                raise SnapshotError('SOURCE_RESPONSE_ENDPOINT_MISMATCH')
            return payload.get('data')
        finally:
            await response.dispose()

    async def historical_orders(self, phone, member, shop, cards, recent):
        """Normal member-consumption report, scoped to verified member AND card.

        Read at most 20 cards / 20 ledger rows per card / 40 order details per
        member. Truncation is explicit; dates are a fixed source-history range,
        never customer filters. No exports, financial writes or source DB access.
        """
        groups, warning = {}, ''
        deadline = monotonic() + 180
        if not cards:
            return [], ''
        stores = self.config['stores']
        source_ids = sorted(int(key) for key in stores if re.fullmatch(r'[0-9]{1,10}', key))
        if not source_ids or int(shop) not in source_ids:
            raise SnapshotError('SOURCE_STORE_UNMAPPED')
        numbers = list(dict.fromkeys(str(card['number']).strip() for card in cards))
        if len(numbers) > 20:
            warning = 'SOURCE_COLLECTION_LIMIT'
        recent_ids = {str(row.get('order_id')) for row in recent if isinstance(row, dict)} if isinstance(recent, list) else set()
        for number in numbers[:20]:
            if monotonic() >= deadline:
                warning = warning or 'SOURCE_TIMEOUT'
                break
            try:
                report = await self.request('history', dict(mobile=phone, card_number=number, type='30',
                    start_time='2000-01-01 00:00:00', end_time=datetime.now(CN).strftime('%Y-%m-%d 23:59:59'),
                    page='1', limit='20', user_ids=json.dumps(source_ids), traceTenant=shop))
                if not isinstance(report, dict) or not isinstance(report.get('data'), list) or not isinstance(report.get('page'), dict):
                    raise SnapshotError('SOURCE_RESPONSE_INVALID')
                rows, page = report['data'], report['page']
                count = page.get('itemCount')
                if type(count) is not int or count < len(rows) or len(rows) > 20:
                    raise SnapshotError('SOURCE_ORDERS_INCOMPLETE')
                if count > len(rows):
                    warning = warning or 'SOURCE_COLLECTION_LIMIT'
                # Multiple debits on one owned card/order need their combined
                # actual debit, not the whole ticket (which may include others).
                card_groups, seen_rows = {}, set()
                for row in rows:
                    if not isinstance(row, dict):
                        raise SnapshotError('SOURCE_ORDER_INVALID')
                    if str(row.get('member_id')) != member or str(row.get('card_number', '')).strip() != number:
                        continue  # Source filters may be fuzzy; never use masked phone as proof.
                    if str(row.get('type')) != '30':
                        raise SnapshotError('SOURCE_ORDER_INVALID')
                    oid, ref, user = str(row.get('order_id', '')), str(row.get('order_number', '')).strip(), str(row.get('user_id', ''))
                    if not re.fullmatch(r'[0-9]{1,80}', oid) or not ref or len(ref) > 100:
                        raise SnapshotError('SOURCE_ORDER_INVALID')
                    scope = store_id(row.get('user_name'), stores, user)
                    debit = money(-Decimal(str(row['money'])))
                    if debit <= 0 or money(row['before_money']) - debit != money(row['after_money']):
                        raise SnapshotError('SOURCE_ORDER_AMOUNT_INVALID')
                    if oid in recent_ids:
                        continue
                    fingerprint = (oid, user, str(row['before_money']), str(row['after_money']), str(row.get('updated_at')))
                    if fingerprint in seen_rows:
                        raise SnapshotError('SOURCE_ORDER_CONFLICT')
                    seen_rows.add(fingerprint)
                    key = (oid, user)
                    group = card_groups.setdefault(key, dict(reference=ref, scope=scope, amount=0))
                    if group['reference'] != ref or group['scope'] != scope:
                        raise SnapshotError('SOURCE_ORDER_CONFLICT')
                    group['amount'] += debit
                for key, group in card_groups.items():
                    old = groups.get(key)
                    if old and (old['reference'] != group['reference'] or old['scope'] != group['scope']):
                        raise SnapshotError('SOURCE_ORDER_CONFLICT')
                for key, group in card_groups.items():
                    if key in groups:
                        groups[key]['amount'] += group['amount']
                    else:
                        groups[key] = group
            except (NeedsLogin, AccessStopped):
                raise
            except Exception as exc:
                warning = warning or (error_code(exc) if isinstance(exc, SnapshotError) else 'SOURCE_ORDER_INVALID')
        orders = []
        if len(groups) > 40:
            warning = warning or 'SOURCE_COLLECTION_LIMIT'
        for (oid, user), group in list(groups.items())[:40]:
            if monotonic() >= deadline:
                warning = warning or 'SOURCE_TIMEOUT'
                break
            try:
                detail = await self.request('orderDetail', {'order_id': oid, 'user_id': user, 'traceTenant': shop})
                if not isinstance(detail, dict) or str(detail.get('order_id')) != oid or str(detail.get('order_number', '')).strip() != group['reference']:
                    raise SnapshotError('SOURCE_ORDER_CONFLICT')
                if type(detail.get('status')) is not int or detail['status'] != 10:
                    raise SnapshotError('SOURCE_ORDER_STATUS_UNKNOWN')
                if group['amount'] > money(detail.get('total_fee')):
                    raise SnapshotError('SOURCE_ORDER_AMOUNT_INVALID')
                # Cross-check the whole ticket's payment breakdown. If a second
                # owned card/page was unavailable, never publish a smaller sum
                # as though it were the verified payment for that receipt.
                payments = detail.get('payment_list')
                if not isinstance(payments, list):
                    raise SnapshotError('SOURCE_ORDER_AMOUNT_INVALID')
                paid = 0
                for payment in payments:
                    title = str(payment.get('title_str') or '').strip()
                    card_match = re.search(r'会员卡\s*([^\s]+)$', title)
                    if card_match and card_match[1] in numbers:
                        paid += money(payment['money'])
                if paid != group['amount']:
                    raise SnapshotError('SOURCE_ORDER_AMOUNT_INVALID')
                projects = detail.get('consume_list')
                if not isinstance(projects, list) or not projects:
                    raise SnapshotError('SOURCE_PROJECT_MISSING')
                names = []
                for item in projects:
                    name = str(item.get('project_str') or '').strip()
                    match = re.fullmatch(r'\[[0-9]+\]\[(.+)\]', name)
                    if not match:
                        raise SnapshotError('SOURCE_PROJECT_MISSING')
                    names.append({'project_name': match[1]})
                order = dict(order_id=oid, order_number=group['reference'], user_id=user, finish_at=detail.get('finish_at'),
                             total_fee=str(Decimal(group['amount']) / 100), status_str='正常', consume_list=names)
                order_snapshot([{'orders': [order]}], stores)
                orders.append(order)
            except (NeedsLogin, AccessStopped):
                raise
            except Exception as exc:
                warning = warning or (error_code(exc) if isinstance(exc, SnapshotError) else 'SOURCE_ORDER_INVALID')
        return orders, warning

    async def collect(self, phone):
        if not re.fullmatch(r'\+?[0-9]{5,20}', phone):
            raise SnapshotError('SOURCE_PHONE_INVALID')
        found = await self.request('find', {'mobile': phone})
        if not isinstance(found, list) or len(found) > 10:
            raise SnapshotError('SOURCE_MEMBER_COUNT_INVALID')
        sources, seen = [], set()
        for match in found:
            if not isinstance(match, dict):
                raise SnapshotError('SOURCE_MEMBER_ID_INVALID')
            shop, member = str(match.get('user_id', '')), str(match.get('id', ''))
            if not re.fullmatch(r'[0-9]{1,32}', shop) or not re.fullmatch(r'[0-9]{1,32}', member):
                raise SnapshotError('SOURCE_MEMBER_ID_INVALID')
            if member in seen:
                continue
            seen.add(member)
            profile = await self.request('profile', {'id': member})
            # Never trust a masked search row or collect a different member's cards.
            if not isinstance(profile, dict) or str(profile.get('id')) != member:
                raise SnapshotError('SOURCE_IDENTITY_MISMATCH')
            if str(profile.get('mobile', '')).strip() != phone:
                # The counter's search is fuzzy: an exact number also returns
                # historical numbers ending in !. They are separate identities,
                # not permission to merge gift cards or other people's accounts.
                # Ignore them before reading cards/history, but keep inspecting
                # the result set so they cannot block a later exact-phone hit.
                continue
            summary = await self.request('summary', {'id': member})
            if not isinstance(summary, dict) or type(summary.get('store_card_count')) is not int or not 0 <= summary['store_card_count'] <= 200:
                raise SnapshotError('SOURCE_CARDS_INCOMPLETE')
            cards = await self.request('cards', {'member_id': member, 'type': '10'}) if summary['store_card_count'] else []
            orders, orders_error = [], ''
            try:
                orders = await self.request('orders', {'id': member})
            except (NeedsLogin, AccessStopped):
                raise
            except Exception as exc:
                # An unavailable history endpoint cannot invalidate independently
                # complete card data. Authentication/access failures still stop.
                orders_error = error_code(exc)
                if orders_error == 'UNEXPECTED_ERROR':
                    orders_error = 'SOURCE_ORDERS_UNAVAILABLE'
            source = dict(memberId=member, profile=profile, summary=summary, cards=cards,
                          orders=orders, ordersError=orders_error)
            # Verify full card identity/count/amounts before reading historical
            # card numbers. Failed history never authorizes a partial card list.
            snapshot(phone, [source], self.config['stores'])
            try:
                history, history_error = await self.historical_orders(phone, member, shop, cards, orders)
            except (NeedsLogin, AccessStopped):
                raise
            except Exception as exc:
                history, history_error = [], error_code(exc)
                if history_error == 'UNEXPECTED_ERROR':
                    history_error = 'SOURCE_ORDERS_UNAVAILABLE'
            source.update(historyAttempted=True, historyOrders=history, historyError=history_error)
            sources.append(source)
        if found and not sources:
            # Preserve the previous verified data when all search candidates
            # fail identity checks; this is not a confirmed empty account.
            raise SnapshotError('SOURCE_IDENTITY_MISMATCH')
        return snapshot(phone, sources, self.config['stores'])


async def collect(config, phone, query=None):
    if query is not None:
        return await query.collect(phone)
    async with MemberQuery(config) as own_query:
        return await own_query.collect(phone)


def load_config(path):
    config = json.loads(path.read_text(encoding='utf-8-sig'))
    for key in ('state', 'storesFile'):
        value = Path(config[key])
        config[key] = str(value if value.is_absolute() else (path.parent / value).resolve())
    config['stores'] = json.loads(Path(config['storesFile']).read_text(encoding='utf-8-sig'))['stores']
    return config


async def run(config, max_jobs, max_run_seconds=600):
    from contextlib import AsyncExitStack
    auth = None
    if config.get('state'):
        from session_auth import SessionAuth
        auth = SessionAuth(config)
    completed = 0
    deadline = monotonic() + max_run_seconds
    async with AsyncExitStack() as stack:
        query = None
        for _ in range(max_jobs):
            if monotonic() >= deadline:
                print('BATCH_PAUSED jobs=' + str(completed) + '; remaining jobs continue automatically', flush=True)
                break
            job = api(config, 'claim', {}).get('job')
            if not job:
                print('IDLE' if not completed else 'DONE jobs=' + str(completed), flush=True)
                break
            result = {key: job[key] for key in ('customerProfileId', 'leaseToken')}
            started = monotonic()
            try:
                if auth and auth.configured() and auth.blocked():
                    raise NeedsLogin('SERVER_LOGIN_PAUSED')
                if query is None:
                    query = await stack.enter_async_context(MemberQuery(config))
                data = await asyncio.wait_for(collect(config, str(job['phone']), query), timeout=120)
            except NeedsLogin as exc:
                data = failed(exc, 'LOGIN_REQUIRED')
                if auth and auth.configured():
                    try:
                        # Dispose the invalid connection/token before a normal sign-in.
                        await stack.aclose()
                        query = None
                        if await auth.recover():
                            try:
                                query = await stack.enter_async_context(MemberQuery(config))
                                data = await asyncio.wait_for(collect(config, str(job['phone']), query), timeout=120)
                            except NeedsLogin as exc:
                                auth.reject_new_session()
                                data = failed(exc, 'LOGIN_REQUIRED')
                            except Exception as exc:
                                data = failed(exc)
                    except Exception as exc:
                        # Authentication errors never expose passwords, cookies or source HTML.
                        print('AUTH_FAILED type=' + type(exc).__name__, flush=True)
                        data = {'state': 'LOGIN_REQUIRED'}
            except AccessStopped as exc:
                data = failed(exc)
            except Exception as exc:
                # Exception text can contain source URLs, names and browser cookies.
                data = failed(exc)
            if auth and data['state'] in ('READY', 'NO_MATCH'):
                try:
                    auth.confirm_success()
                except Exception as exc:
                    print('AUTH_STATUS_FAILED type=' + type(exc).__name__, flush=True)
            result.update(data)
            try:
                outcome = api(config, 'complete', result)
            except Exception:
                if data['state'] == 'READY':
                    with suppress(Exception):
                        api(config, 'complete', {**{key: job[key] for key in ('customerProfileId', 'leaseToken')},
                                                'state': 'ERROR', 'errorCode': 'SYNC_PUBLISH_FAILED'})
                raise
            completed += 1
            print('SYNC state=' + outcome['state'] + ' cards=' + str(outcome.get('cards', 0)) + ' orders=' + str(outcome.get('orders', 0)) + ' duration_ms=' + str(round((monotonic() - started) * 1000)) + ' mode=MEMBER_QUERY', flush=True)
            if data.get('historyError'):
                print('HISTORY_DEFERRED code=' + data['historyError'], flush=True)
            if data['state'] == 'LOGIN_REQUIRED' or (data['state'] == 'ERROR' and data.get('errorCode') not in MEMBER_ERROR_CODES):
                break
    print('BATCH_DONE jobs=' + str(completed), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--max-jobs', type=int, default=10)
    parser.add_argument('--max-run-seconds', type=int, default=600)
    parser.add_argument('--status', action='store_true', help='Show automatic schedule and queue counts without collecting source data')
    args = parser.parse_args()
    if not 1 <= args.max_jobs <= 10:
        parser.error('max-jobs must be 1..10')
    if not 60 <= args.max_run_seconds <= 600:
        parser.error('max-run-seconds must be 60..600')
    if args.status:
        print(json.dumps(api(load_config(args.config.resolve()), 'status', {}), ensure_ascii=False))
        return
    # A systemd oneshot already excludes overlap. This lock also protects manual/Windows runs.
    lock = args.config.resolve().with_suffix('.lock')
    try:
        stream = lock.open('a+b')
        if os.name == 'nt':
            import msvcrt
            stream.seek(0); stream.write(b'0'); stream.flush(); stream.seek(0)
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        print('ALREADY_RUNNING', flush=True)
        return
    try:
        asyncio.run(run(load_config(args.config.resolve()), args.max_jobs, args.max_run_seconds))
    except Exception as exc:
        print('STOP type=' + type(exc).__name__ + ((' code=' + str(exc)) if isinstance(exc, SnapshotError) else ''), flush=True)
        raise SystemExit(1) from None
    finally:
        stream.close()


if __name__ == '__main__':
    main()
