"""Offline contract tests. Exercise the real HTTP encoder/parser over an in-memory socket."""
import importlib.util
import io
import json
import os
from pathlib import Path
import secrets
import socket
import sys
import unittest
from unittest.mock import Mock, patch


def load_script(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# Use the same file imports as the two existing downstream CLIs (including under python -I).
bootstrap = load_script('audit-auth-admin-roles').bootstrap
cutover = load_script('auth-role-cutover-api-smoke')
users = load_script('business-ucid-api-smoke').api
BASE = 'http://localhost:5010'
PATH = '/auth/me'
TOKEN = secrets.token_urlsafe(16)


class LocalGatewayTest(unittest.TestCase):
    def setUp(self):
        def patched(target, **kwargs):
            p = patch(target, **kwargs)
            self.addCleanup(p.stop)
            return p.start()

        self.socket = patched('socket.socket', side_effect=AssertionError('unexpected connection'))
        patched('socket.getaddrinfo', side_effect=AssertionError('unexpected name resolution'))
        patched('pathlib.Path.read_text', side_effect=AssertionError('unexpected file read'))
        proxy = patch.dict(os.environ, {'http_proxy': 'http://proxy.invalid:8080', 'no_proxy': ''})
        self.addCleanup(proxy.stop)
        proxy.start()

    def reply(self, status=200, body=b'{}', location=None):
        # Only one connection is available, even when the response supplies a Location.
        headers = f'HTTP/1.1 {status} Fixture\r\nContent-Length: {len(body)}\r\n'
        if location:
            headers += f'Location: {location}\r\n'
        sock = Mock(spec=['connect', 'sendall', 'makefile', 'close', 'settimeout'])
        sock.makefile.return_value = io.BytesIO((headers + '\r\n').encode('ascii') + body)
        self.socket.reset_mock()
        self.socket.side_effect = [sock]
        return sock

    def assert_request(self, sock, target, authority, timeout, method='GET'):
        ipv6 = authority.startswith('[')
        host, _, port = authority.rpartition(':')
        self.socket.assert_called_once_with(socket.AF_INET6 if ipv6 else socket.AF_INET, socket.SOCK_STREAM)
        sock.connect.assert_called_once_with((host.strip('[]'), int(port)))
        sock.settimeout.assert_called_once_with(timeout)
        sock.close.assert_called_once()
        wire = b''.join(args[0] for args, _ in sock.sendall.call_args_list)
        headers, body = wire.split(b'\r\n\r\n', 1)
        lines = headers.decode('ascii').split('\r\n')
        self.assertEqual(lines[0], f'{method} {target} HTTP/1.1')
        self.assertEqual([h for h in lines if h.lower().startswith('host:')], ['Host: ' + authority])
        return lines[1:], body

    def test_bootstrap_login_and_expected_rejection(self):
        password = secrets.token_urlsafe(12)
        sock = self.reply(body=json.dumps({'success': True, 'data': {'accessToken': TOKEN}}).encode())
        self.assertEqual(bootstrap.login(BASE, 'sample', password), TOKEN)
        headers, body = self.assert_request(sock, '/auth/login', '127.0.0.1:5010', 20, 'POST')
        self.assertIn('Content-Type: application/json', headers)
        self.assertEqual(json.loads(body), {'username': 'sample', 'password': password})
        sock = self.reply(400)
        bootstrap.expect_rejected(BASE, '/auth/me/profile', TOKEN, 400, {}, 'PATCH')
        headers, _ = self.assert_request(sock, '/auth/me/profile', '127.0.0.1:5010', 20, 'PATCH')
        self.assertIn('Authorization: Bearer ' + TOKEN, headers)

    def test_smoke_status_body_probe_headers_and_timeout(self):
        target = '/auth/users?keyword=%E9%97%A8+A%2FB&page=1'
        sock = self.reply(409, b'{"code":"CONFLICT"}')
        self.assertEqual(cutover.call(BASE, target, TOKEN), (409, {'code': 'CONFLICT'}))
        self.assert_request(sock, target, '127.0.0.1:5010', 30)
        sock = self.reply(401, b'no json')
        status = users.call('http://[::1]:65535', 'GET', PATH, extra_headers={
            'X-User-Id': '1', 'X-Authenticated-Principal': 'true'}, timeout=240)
        self.assertEqual(status, (401, {}))
        headers, _ = self.assert_request(sock, PATH, '[::1]:65535', 240)
        self.assertIn('X-User-Id: 1', headers)
        self.assertIn('X-Authenticated-Principal: true', headers)
        self.reply(204, b'')
        self.assertEqual(users.call(BASE, 'GET', PATH), (204, {}))

    def test_redirect_is_one_response_not_another_request(self):
        for send, raises, timeout in (
            (lambda: bootstrap.request(BASE, PATH, TOKEN), True, 20),
            (lambda: bootstrap.expect_rejected(BASE, PATH, TOKEN, 403), True, 20),
            (lambda: cutover.call(BASE, PATH, TOKEN), False, 30),
            (lambda: users.call(BASE, 'GET', PATH, TOKEN), False, 60),
        ):
            with self.subTest(send=send):
                sock = self.reply(307, b'', location='http://elsewhere.invalid/')
                if raises:
                    with self.assertRaisesRegex(RuntimeError, 'HTTP 307'):
                        send()
                else:
                    self.assertEqual(send(), (307, {}))
                self.assert_request(sock, PATH, '127.0.0.1:5010', timeout)

    def test_invalid_inputs_are_rejected_before_socket_creation(self):
        for base in ('http://elsewhere.invalid:5010', 'https://localhost:5010', BASE + '/',
                     'http://name@localhost:5010', 'http://localhost', 'http://localhost:0',
                     'http://localhost:65536', 'http://localhost:+80', 'http://localhost:５０'):
            for send in (lambda: bootstrap.request(base, PATH),
                         lambda: bootstrap.expect_rejected(base, PATH, TOKEN, 403),
                         lambda: cutover.call(base, PATH), lambda: users.call(base, 'GET', PATH)):
                with self.subTest(base=base), self.assertRaises(RuntimeError):
                    send()
        for path in ('relative', '//invalid', BASE, '/a/../b', '/a%2Fb', '/a\\b', '/a#b',
                     '/a b', '/a\n', '/a?x=%', '/a?x=%0A'):
            with self.subTest(path=path), self.assertRaises(RuntimeError):
                users.call(BASE, 'GET', path, TOKEN)
        for headers in ({'hOsT': 'localhost'}, {'Authorization': 'other'}, {'Forwarded': 'x'},
                        {'Content-Length': '0'}, {'X-User-Id': '1\n'}, {'X-User-Id': '1', 'x-user-id': '2'}):
            with self.subTest(headers=headers), self.assertRaises(RuntimeError):
                users.call(BASE, 'GET', PATH, TOKEN, extra_headers=headers)
        with self.assertRaises(RuntimeError):
            cutover.call(BASE, PATH, 'invalid\r')
        with self.assertRaises(RuntimeError):
            bootstrap.request(BASE, PATH, method='CONNECT')
        self.socket.assert_not_called()

    def test_cli_host_policies_and_explicit_apply(self):
        with patch.object(sys, 'argv', ['bootstrap']), patch.object(bootstrap, 'read_env') as env:
            with self.assertRaisesRegex(RuntimeError, '--apply-development'):
                bootstrap.main()
            env.assert_not_called()

        class ReachedLogin(Exception):
            pass

        for cli, auth, args, allowed in (
            (bootstrap, bootstrap, ['--apply-development'], {'LOCALHOST', '[::1]'}),
            (cutover, cutover.bootstrap, [], {'LOCALHOST', '[::1]', '0.0.0.0', '::'}),
            (users, users, [], {'::1', '0.0.0.0', '::'}),
        ):
            for host in ('', '127.0.0.1', 'localhost', 'LOCALHOST', '[::1]', '::1', '0.0.0.0', '::'):
                password = secrets.token_urlsafe(12)
                config = {'HOST_BIND_ADDRESS': host, 'AUTH_ADMIN_USERNAME': 'sample', 'AUTH_ADMIN_PASSWORD': password}
                with (self.subTest(cli=cli.__name__, host=host), patch.object(sys, 'argv', ['cli', *args]),
                      patch.object(auth, 'read_env', return_value=config if cli is users else ('', config)),
                      patch.object(auth, 'login', side_effect=ReachedLogin) as login):
                    if host in {'', '127.0.0.1', 'localhost'} | allowed:
                        with self.assertRaises(ReachedLogin):
                            cli.main()
                        literal = '[::1]' if host in ('[::1]', '::1') else '127.0.0.1'
                        login.assert_called_once_with(f'http://{literal}:5010', 'sample', password)
                    else:
                        with self.assertRaises(RuntimeError):
                            cli.main()
                        login.assert_not_called()
        self.socket.assert_not_called()


if __name__ == '__main__':
    unittest.main()
