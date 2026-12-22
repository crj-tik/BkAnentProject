#!/usr/bin/env python3
"""Publish selected development templates; shared transport for the guarded r01 synchronizer."""
import argparse
import hashlib
import http.client
import json
import os
import time
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request

ALLOWED = frozenset({
    "auth-service.yaml", "gateway.yaml", "agent-service.yaml", "listing-master-service.yaml",
    "customer-service.yaml", "marketing-content-service.yaml", "media-worker-service.yaml",
    "notification-service.yaml", "interview-service.yaml",
    "memory-service.yaml", "rag-service.yaml", "platform-operations-service.yaml",
})
NAMESPACE = "BK-AGENT"
GROUP = "DEFAULT_GROUP"
LOCAL = "http://127.0.0.1:8848"
CONFIG = "/nacos/v1/cs/configs"
MAX_BYTES = 4 * 1024 * 1024


def normalize(content):
    return content.replace(b"\r\n", b"\n").replace(b"\r", b"\n")


def selected_ids(namespace, group, selection):
    ids = selection.split()
    if (namespace != NAMESPACE or group != GROUP or not ids or not set(ids) <= ALLOWED
            or len(ids) != len(set(ids))):
        raise ValueError("Explicit BK-AGENT/DEFAULT_GROUP authorized data IDs required")
    return ids


def template(directory, name):
    path = directory / name
    if name not in ALLOWED or not path.is_file() or path.resolve() != directory.resolve() / name:
        raise ValueError("Expected regular local template")
    data = path.read_bytes()
    if not data or len(data) > MAX_BYTES:
        raise ValueError("Invalid template size")
    data.decode("utf-8")
    return data


class RejectRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ValueError("Nacos redirects are not authorized")


class Nacos:
    def __init__(self, base):
        if base not in ("http://nacos:8848", LOCAL):
            raise ValueError("Unapproved Nacos publication target")
        self.base = base
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), RejectRedirects())
        self.config_token = None

    def _request(self, path, values, method, token=None, headers=None):
        encoded = urllib.parse.urlencode(values).encode("ascii")
        url = self.base + path
        if method == "GET":
            url += "?" + encoded.decode("ascii") if encoded else ""
            encoded = None
        headers = dict(headers or {})
        if token:
            headers["Authorization"] = "Bearer " + token
        req = urllib.request.Request(url, data=encoded, headers=headers, method=method)
        with self.opener.open(req, timeout=15) as response:
            data = response.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                raise ValueError("Nacos response too large")
            return data

    def login(self, username, password):
        if not username or not password:
            raise ValueError("Explicit Nacos Admin publication credentials required")
        login = json.loads(self._request("/nacos/v3/auth/user/login", {
            "username": username, "password": password}, "POST"))
        payload = login.get("data", login) if isinstance(login, dict) else None
        token = payload.get("accessToken") if isinstance(payload, dict) else None
        if not isinstance(token, str) or not token or "\n" in token or "\r" in token:
            raise ValueError("Nacos login did not return a token")
        return token

    def require_namespace(self, admin_token):
        result = json.loads(self._request("/nacos/v3/admin/core/namespace/list", {}, "GET", admin_token))
        rows = result.get("data") if isinstance(result, dict) and result.get("code") == 0 else None
        if not isinstance(rows, list) or not any(isinstance(r, dict) and r.get("namespace") == NAMESPACE for r in rows):
            raise ValueError("Required namespace entity not found")

    @staticmethod
    def _params(name):
        if name not in ALLOWED:
            raise ValueError("Unauthorized data ID")
        return {"tenant": NAMESPACE, "group": GROUP, "dataId": name}

    def read(self, name):
        try:
            return self._request(CONFIG, self._params(name), "GET", self.config_token)
        except urllib.error.HTTPError as exc:
            with exc:
                # 其它路由、鉴权层的 404 不能作为允许创建的依据。
                if exc.code == 404 and exc.read(128).strip() == b"config data not exist":
                    return None
                raise

    def publish(self, name, content, cas=None):
        values = {**self._params(name), "type": "yaml", "content": content}
        result = self._request(CONFIG, values, "POST", self.config_token, {"casMd5": cas} if cas else {})
        if result.strip() != b"true":
            raise ValueError("Nacos rejected publication")
        # 发布响应丢失或 CAS 失败时不重发；仅为异步缓存刷新重试回读。
        deadline = time.monotonic() + 30
        while True:
            actual = self.read(name)
            if actual is not None and normalize(actual) == normalize(content):
                return
            if time.monotonic() >= deadline:
                raise ValueError("Nacos read-back differs from selected template")
            time.sleep(1)


def main(check_only=False):
    ids = selected_ids(os.environ.get("NACOS_NAMESPACE", ""), os.environ.get("NACOS_CONFIG_GROUP", GROUP),
                       os.environ.get("NACOS_CONFIG_DATA_IDS", ""))
    auth = os.environ.get("NACOS_AUTH_ENABLE", "")
    if auth not in ("true", "false"):
        raise ValueError("Explicit Nacos authentication mode required")
    directory = Path(os.environ.get("NACOS_TEMPLATE_DIR", "/config"))
    contents = {name: template(directory, name) for name in ids}
    api = Nacos(os.environ.get("NACOS_PUBLISH_BASE", "http://nacos:8848"))
    if auth == "true":
        api.config_token = api.login(os.environ.get("NACOS_ADMIN_USERNAME", ""), os.environ.get("NACOS_ADMIN_PASSWORD", ""))
    for name, content in contents.items():
        if check_only:
            # 已开通的开发卷只比对前像。缺失或漂移交给受控同步处理，重启不得覆盖。
            actual = api.read(name)
            if actual is None or normalize(actual) != normalize(content):
                raise ValueError("Missing or different Nacos template")
            print("Verified existing template", NAMESPACE, GROUP, name)
            continue
        api.publish(name, content)
        print("Verified publication", NAMESPACE, GROUP, name, "sha256=" + hashlib.sha256(content).hexdigest())


if __name__ == "__main__":
    try:
        parser = argparse.ArgumentParser()
        parser.add_argument("--check-only", action="store_true")
        main(parser.parse_args().check_only)
    except (ValueError, OSError, http.client.HTTPException) as exc:
        print("Nacos publication failed:", type(exc).__name__, "(response/credentials withheld)")
        raise SystemExit(1)
