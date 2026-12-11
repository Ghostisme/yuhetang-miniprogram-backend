"""Exercise the actual headless browser using intercepted, synthetic login pages."""
import asyncio
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import sys
import tempfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'deploy/ku52-sync'))
import session_auth as A
from playwright.async_api import async_playwright


async def main():
    output = []
    async with async_playwright() as real:
        real_launch = real.chromium.launch
        seen = []
        async def launch(**kwargs):
            assert kwargs == {'headless': True}
            browser = await real_launch(**kwargs)
            original_new = browser.new_context
            async def new_context(**kwargs):
                context = await original_new(**kwargs)
                original_route = context.route
                async def fake_source(route):
                    request = route.request
                    seen.append(request.url)
                    if request.url.endswith('/v2/login2.html'):
                        await route.fulfill(status=200, content_type='text/html', body='''
                            <input class="js-login-username"><input class="password" type="password">
                            <button class="js-login">login</button><script>
                            document.querySelector('button').onclick=async()=>{
                              const r=await fetch('/fixture-session',{method:'POST',headers:{'Content-Type':'application/json'},
                                body:JSON.stringify({username:document.querySelector('.js-login-username').value,
                                  password:document.querySelector('.password').value})});
                              if(r.ok)location.href='/v3/index.html';
                            };</script>''')
                    elif request.url.endswith('/fixture-session'):
                        assert request.post_data_json == {'username': 'synthetic-user', 'password': 'synthetic-pass'}
                        await route.fulfill(status=200, headers={
                            'Set-Cookie': 'employee-token=synthetic-browser-token; Path=/; Secure; SameSite=Lax'}, body='ok')
                    elif request.url.endswith('/v3/index.html'):
                        await route.fulfill(status=200, content_type='text/html', body='<h1>synthetic counter</h1>')
                    else:
                        raise AssertionError('Unexpected network path in offline fixture')
                async def route_then_fixture(pattern, handler):
                    await original_route(pattern, handler)
                    await original_route('https://www.ku52.cn/**', fake_source)
                context.route = route_then_fixture
                return context
            browser.new_context = new_context
            return browser
        class Starter:
            async def __aenter__(self):
                return real
            async def __aexit__(self, *args):
                pass
        with patch('playwright.async_api.async_playwright', return_value=Starter()), \
             patch.object(real.chromium, 'launch', side_effect=launch):
            state = await A.browser_login({'username': 'synthetic-user', 'password': 'synthetic-pass'})
            assert state['cookies'][0]['value'] == 'synthetic-browser-token'
            assert len([url for url in seen if url.endswith('/fixture-session')]) == 1
            output.append('headless normal form -> cookie -> successful page; exactly one password submission')
            # Exercise private persistence and the distinct verified-query transition.
            with tempfile.TemporaryDirectory() as directory:
                manager = A.SessionAuth({'state': str(Path(directory) / 'state.json')})
                A.atomic_write(manager.credentials, {'enabled': True, 'username': 'synthetic-user', 'password': 'synthetic-pass'})
                capture = io.StringIO()
                with redirect_stdout(capture):
                    assert await manager.recover()
                    assert manager.public_status()['state'] == 'SESSION_SAVED'
                    manager.confirm_success()
                assert manager.public_status()['state'] == 'READY'
                assert 'synthetic-pass' not in capture.getvalue()
                output.append('real browser -> atomic private session -> verified-source transition; no credential logging')
    report = {'passed': True, 'scope': 'LOCAL_INTERCEPTED_SYNTHETIC_PAGES_ONLY', 'checks': output,
              'liveKu52LoginVerified': False, 'serverDeploymentVerified': False}
    destination = ROOT / 'work/ku52-auto-login/browser-report.json'
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps(report, ensure_ascii=False))


if __name__ == '__main__':
    asyncio.run(main())
