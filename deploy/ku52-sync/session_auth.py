"""Bounded server-side KU52 sign-in. No account/card writes; no secrets in logs."""
from __future__ import annotations

import asyncio
from contextlib import suppress
from datetime import datetime, timezone, timedelta
import hashlib
import json
import math
import os
from pathlib import Path
import stat
import tempfile
import time
from urllib.parse import urlsplit

LOGIN_URL = 'https://www.ku52.cn/v2/login2.html'
CN = timezone(timedelta(hours=8))
LOGIN_TIMEOUT = 55


class AuthFailure(RuntimeError):
    """Only fixed codes may leave the authentication boundary."""


def trusted_url(value):
    try:
        parsed = urlsplit(value)
        host = (parsed.hostname or '').lower()
        return (parsed.scheme == 'https' and parsed.port in (None, 443)
                and not parsed.username and not parsed.password
                and (host == 'ku52.cn' or host.endswith('.ku52.cn')))
    except ValueError:
        return False


def private_read(path, maximum=4_000_000):
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= maximum:
        raise AuthFailure('PRIVATE_FILE_INVALID')
    info = path.stat()
    if os.name != 'nt' and (info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) & 0o077):
        raise AuthFailure('PRIVATE_FILE_PERMISSIONS')
    return path.read_bytes()


def atomic_write(path, value):
    if path.is_symlink() or path.parent.is_symlink():
        raise AuthFailure('PRIVATE_PATH_INVALID')
    data = json.dumps(value, ensure_ascii=False).encode('utf-8')
    fd, temporary = tempfile.mkstemp(prefix='.' + path.name + '-', dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, 0o600)
        os.replace(temporary, path)
    finally:
        Path(temporary).unlink(missing_ok=True)


def normalized_session(value):
    """Only load same-source cookies; require one usable worker token."""
    if not isinstance(value, dict) or not isinstance(value.get('cookies'), list):
        raise AuthFailure('SESSION_INVALID')
    cookies = [c for c in value['cookies'] if isinstance(c, dict)
               and str(c.get('domain', '')).lower().lstrip('.') in ('ku52.cn', 'www.ku52.cn')]
    tokens = set()
    for cookie in cookies:
        if cookie.get('name') != 'employee-token':
            continue
        token, expires = cookie.get('value'), cookie.get('expires', -1)
        if (not isinstance(token, str) or not token or len(token) > 4096
                or any(ord(c) < 33 or ord(c) > 126 for c in token)
                or type(expires) not in (int, float) or not math.isfinite(expires)
                or (expires != -1 and expires <= time.time())):
            raise AuthFailure('SESSION_INVALID')
        tokens.add(token)
    if len(tokens) != 1:
        raise AuthFailure('SESSION_INVALID')
    origins = [o for o in value.get('origins', []) if isinstance(o, dict) and trusted_url(o.get('origin', ''))]
    return {'cookies': cookies, 'origins': origins}


async def browser_login(credentials, previous=None):
    """Use the existing normal login form once. Never retry a password here."""
    from playwright.async_api import async_playwright, TimeoutError as BrowserTimeout
    async with async_playwright() as playwright:
        try:
            browser = await playwright.chromium.launch(headless=True)
        except Exception:
            raise AuthFailure('BROWSER_UNAVAILABLE') from None
        try:
            context = await browser.new_context(storage_state=previous, locale='zh-CN', timezone_id='Asia/Shanghai')
            context.set_default_timeout(12000)
            # Assets/subdomains of KU52 are permitted, credentials never leave KU52.
            async def route_request(route):
                await (route.continue_() if trusted_url(route.request.url) else route.abort())
            await context.route('**/*', route_request)
            page = await context.new_page()
            response = await page.goto(LOGIN_URL, wait_until='domcontentloaded', timeout=20000)
            if not trusted_url(page.url):
                raise AuthFailure('LOGIN_ORIGIN_CHANGED')
            if response is not None and response.status >= 400:
                raise AuthFailure('LOGIN_NETWORK_ERROR')
            # If the saved browser context already logs in, don't submit a password.
            if '/login' not in urlsplit(page.url).path:
                with suppress(AuthFailure):
                    return normalized_session(await context.storage_state())
            await page.locator('.js-login-username').fill(credentials['username'])
            await page.locator('input.password').fill(credentials['password'])
            if not trusted_url(page.url):
                raise AuthFailure('LOGIN_ORIGIN_CHANGED')
            await page.locator('.js-login').click(no_wait_after=True)
            limit = time.monotonic() + 15
            while time.monotonic() < limit:
                if not trusted_url(page.url):
                    raise AuthFailure('LOGIN_ORIGIN_CHANGED')
                if '/login' not in urlsplit(page.url).path:
                    with suppress(AuthFailure):
                        return normalized_session(await context.storage_state())
                await asyncio.sleep(0.25)
            # Don't infer success from HTTP 200 or a cookie on the login page.
            challenge = page.locator('input[placeholder*="验证码"],input[name*="captcha"],iframe[src*="captcha"],.geetest_panel')
            for i in range(await challenge.count()):
                if await challenge.nth(i).is_visible():
                    raise AuthFailure('CHALLENGE_REQUIRED')
            raise AuthFailure('LOGIN_NOT_COMPLETED')
        except BrowserTimeout:
            raise AuthFailure('LOGIN_NETWORK_ERROR') from None
        finally:
            await browser.close()


class SessionAuth:
    def __init__(self, config):
        self.session = Path(config['state'])
        self.credentials = self.session.parent / 'auto-login.json'
        self.status_file = self.session.parent / 'auto-login-status.json'

    def configured(self):
        return self.credentials.exists()

    def fingerprint(self):
        digest = hashlib.sha256()
        for path in (self.session, self.credentials):
            if path.is_symlink():
                raise AuthFailure('PRIVATE_PATH_INVALID')
            digest.update(path.read_bytes() if path.is_file() else b'MISSING')
            digest.update(b'\0')
        return digest.hexdigest()

    def read_status(self):
        if not self.status_file.exists():
            return {}
        try:
            return json.loads(private_read(self.status_file).decode('utf-8-sig'))
        except (ValueError, OSError, AuthFailure):
            # Never overwrite a corrupt/insecure state and repeatedly submit passwords.
            raise AuthFailure('AUTH_STATUS_INVALID') from None

    def blocked(self):
        if not self.configured():
            return False
        status = self.read_status()
        if status.get('fingerprint') != self.fingerprint():
            return False  # A replaced session or newly configured account can be tried.
        return (status.get('state') in ('ACTION_REQUIRED', 'ATTEMPTING')
                or (status.get('state') == 'RETRY_WAIT' and status.get('nextAttemptEpoch', 0) > time.time()))

    def save_status(self, state, reason, **extra):
        previous = self.read_status()
        value = {k: previous[k] for k in ('lastAttemptAt', 'lastSuccessAt', 'failures') if k in previous}
        value.update(state=state, reason=reason, changedAt=datetime.now(CN).isoformat(timespec='seconds'),
                     fingerprint=self.fingerprint(), **extra)
        atomic_write(self.status_file, value)
        print('AUTH state=' + state + ' reason=' + reason, flush=True)

    def confirm_success(self):
        if self.configured():
            previous = self.read_status()
            if previous.get('state') != 'READY' or previous.get('fingerprint') != self.fingerprint():
                self.save_status('READY', 'SOURCE_QUERY_VERIFIED', failures=0,
                                 lastSuccessAt=datetime.now(CN).isoformat(timespec='seconds'))

    def reject_new_session(self):
        self.save_status('ACTION_REQUIRED', 'NEW_SESSION_REJECTED')

    def public_status(self):
        if not self.configured():
            return {'state': 'NOT_CONFIGURED', 'reason': 'SERVER_CREDENTIALS_MISSING'}
        status = self.read_status()
        result = {k: v for k, v in status.items() if k in
                  ('state', 'reason', 'changedAt', 'lastAttemptAt', 'lastSuccessAt', 'nextAttemptAt', 'failures')}
        if status.get('fingerprint') != self.fingerprint():
            result.update(state='PENDING_CHECK', reason='CONFIG_OR_SESSION_CHANGED')
        return result or {'state': 'PENDING_CHECK', 'reason': 'NOT_ATTEMPTED'}

    async def recover(self, force=False):
        if not self.configured():
            return False
        if not force and self.blocked():
            return False
        try:
            credentials = json.loads(private_read(self.credentials, 16384).decode('utf-8-sig'))
            if (credentials.get('enabled') is not True
                    or not isinstance(credentials.get('username'), str) or not credentials['username'].strip()
                    or not isinstance(credentials.get('password'), str) or not credentials['password']
                    or len(credentials['username']) > 256 or len(credentials['password']) > 1024):
                raise AuthFailure('CREDENTIALS_INVALID')
        except (ValueError, TypeError, AttributeError):
            raise AuthFailure('CREDENTIALS_INVALID') from None
        previous = self.read_status()
        failures = int(previous.get('failures', 0)) if previous.get('fingerprint') == self.fingerprint() else 0
        # A crash/kill after this point must never produce endless password retries.
        self.save_status('ATTEMPTING', 'NORMAL_LOGIN', lastAttemptAt=datetime.now(CN).isoformat(timespec='seconds'))
        try:
            existing = None
            if self.session.is_file():
                with suppress(AuthFailure, ValueError):
                    existing = normalized_session(json.loads(private_read(self.session).decode('utf-8-sig')))
            value = await asyncio.wait_for(browser_login(credentials, existing), timeout=LOGIN_TIMEOUT)
            value = normalized_session(value)
            atomic_write(self.session, value)
            self.save_status('SESSION_SAVED', 'AWAITING_SOURCE_QUERY', failures=0)
            return True
        except asyncio.TimeoutError:
            reason = 'LOGIN_NETWORK_ERROR'
        except AuthFailure as exc:
            reason = str(exc)
        except Exception:
            reason = 'LOGIN_NOT_COMPLETED'  # No exception text can leak credentials/URLs.
        if reason == 'LOGIN_NETWORK_ERROR':
            failures += 1
            seconds = (300, 900, 3600)[min(failures - 1, 2)]
            next_epoch = time.time() + seconds
            self.save_status('RETRY_WAIT', reason, failures=failures, nextAttemptEpoch=next_epoch,
                             nextAttemptAt=datetime.fromtimestamp(next_epoch, CN).isoformat(timespec='seconds'))
        else:
            self.save_status('ACTION_REQUIRED', reason, failures=failures + 1)
        return False
