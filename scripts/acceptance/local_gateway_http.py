"""Direct HTTP for the local acceptance CLIs. Never resolve a name or follow Location."""
from contextlib import closing, contextmanager
from http.client import HTTPConnection, HTTPException
import json
import re
import socket


def _endpoint(host, port):
    if host == '[::1]':
        literal = '::1'
    elif host == '127.0.0.1' or host.lower() == 'localhost':
        literal = '127.0.0.1'
    else:
        raise RuntimeError('Only a local development Gateway is allowed')
    if not re.fullmatch(r'[0-9]{1,5}', port) or not 1 <= int(port) <= 65535:
        raise RuntimeError('Invalid local Gateway port')
    return literal, int(port)


def local_base(host, port):
    literal, port = _endpoint(host, port)
    return f'http://{"[::1]" if literal == "::1" else literal}:{port}'


# Paths use simple route segments; urlencode escapes arbitrary query values, not routes.
_TARGET = re.compile(r'/(?:[A-Za-z0-9._~-]+(?:/[A-Za-z0-9._~-]+)*)?'
                     r'(?:\?(?:[A-Za-z0-9._~+&=-]|%[0-9A-Fa-f]{2})+)?')
_PROBE_HEADERS = {'x-user-id': 'X-User-Id', 'x-authenticated-principal': 'X-Authenticated-Principal'}


@contextmanager
def response(base, method, path, token=None, payload=None, extra_headers=None, *, timeout):
    # Importlib callers also pass base strings directly; never trust just the CLI preflight.
    if not isinstance(base, str) or not base.startswith('http://'):
        raise RuntimeError('Expected a local HTTP Gateway base')
    host, _, port_text = base[len('http://'):].rpartition(':')
    literal, port = _endpoint(host, port_text)
    if (method not in ('GET', 'POST', 'PUT', 'PATCH') or not isinstance(path, str)
            or not _TARGET.fullmatch(path) or re.search(r'%(?:0.|1.|7[fF])', path)
            or any(part in ('.', '..') for part in path.partition('?')[0].split('/'))):
        raise RuntimeError('Invalid local Gateway request target or method')

    headers = {'Accept': 'application/json'}
    if token:
        if not isinstance(token, str) or not re.fullmatch(r'[!-~]+', token):
            raise RuntimeError('Invalid bearer token header')
        headers['Authorization'] = 'Bearer ' + token
    for name, value in (extra_headers or {}).items():
        key = _PROBE_HEADERS.get(name.lower()) if isinstance(name, str) else None
        if not key or key in headers or not isinstance(value, str) or not re.fullmatch(r'[!-~]+', value):
            raise RuntimeError('Invalid acceptance probe header')
        headers[key] = value
    body = None
    if payload is not None:
        headers['Content-Type'] = 'application/json'
        body = json.dumps(payload, ensure_ascii=False).encode('utf-8')

    try:
        with closing(HTTPConnection(literal, port, timeout=timeout)) as conn:
            # Supply the connected socket: no proxy, getaddrinfo, or hostname fallback.
            conn.auto_open = False  # Never fall back to HTTPConnection.connect().
            family = socket.AF_INET6 if literal == '::1' else socket.AF_INET
            conn.sock = socket.socket(family, socket.SOCK_STREAM)
            conn.sock.settimeout(timeout)
            conn.sock.connect((literal, port))
            conn.request(method, path, body=body, headers=headers)
            with conn.getresponse() as reply:
                yield reply
    except (OSError, HTTPException, ValueError) as error:
        raise RuntimeError(f'{method} {path.partition("?")[0]} failed: {type(error).__name__}') from None


def status_json(reply, *, empty_ok=False):
    raw = reply.read()
    try:
        return reply.status, {} if empty_ok and not raw else json.loads(raw)
    except ValueError:
        if 200 <= reply.status < 300:
            raise
        return reply.status, {}
