"""Small HTTPS/JSON client for the examples; no Java bridge or third-party SDK."""

import argparse
import json
from pathlib import Path
import re
import ssl
from urllib.error import HTTPError
from urllib.parse import quote, urlsplit
from urllib.request import build_opener, HTTPRedirectHandler, HTTPSHandler, Request


TERMINAL_STATUSES = {"COMPLETED", "FAILED", "CANCELLED", "COMPENSATED", "COMPENSATION_FAILED"}


class ApiError(RuntimeError):
    def __init__(self, status, method, path):
        self.status = status
        super().__init__(f"Kram returned HTTP {status} for {method} {path}")


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        # Never forward a bearer token to another endpoint through a redirect.
        return None


def path_segment(value):
    return quote(str(value), safe="")


class KramClient:
    def __init__(self, url, token_file, ca_file=None, cert_file=None, key_file=None):
        origin = urlsplit(url)
        if (origin.scheme not in {"https", "http"} or not origin.hostname
                or origin.username or origin.password or origin.query or origin.fragment
                or origin.path not in {"", "/"}):
            raise ValueError("--url must be an HTTP(S) origin, without credentials or a path")
        if origin.scheme == "http" and origin.hostname not in {"localhost", "127.0.0.1", "::1"}:
            raise ValueError("Plain HTTP is permitted only for loopback development")
        if bool(cert_file) != bool(key_file):
            raise ValueError("Supply both --cert-file and --key-file for mTLS")
        self.url = url.rstrip("/")
        self.token_file = Path(token_file)
        handlers = [NoRedirects()]
        if origin.scheme == "https":
            context = ssl.create_default_context(cafile=str(ca_file) if ca_file else None)
            if cert_file:
                context.load_cert_chain(str(cert_file), str(key_file))
            handlers.append(HTTPSHandler(context=context))
        self.opener = build_opener(*handlers)

    def request(self, method, path, body=None, *, idempotency_key=None):
        if not path.startswith("/") or path.startswith("//"):
            raise ValueError("Request path must be relative to the Kram origin")
        if idempotency_key is not None and not re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", idempotency_key):
            raise ValueError("Idempotency key must match [A-Za-z0-9._:-]{1,128}")
        # Reread on each request so tokens can be rotated without restarting.
        token = self.token_file.read_text(encoding="utf-8-sig").strip()
        if not token:
            raise ValueError("Token file is empty")
        data = None if body is None else json.dumps(body).encode("utf-8")
        request = Request(self.url + path, data=data, method=method, headers={
            "Authorization": f"Bearer {token}", "Content-Type": "application/json",
            "Accept": "application/json",
        })
        if idempotency_key is not None:
            request.add_header("Idempotency-Key", idempotency_key)
        try:
            with self.opener.open(request, timeout=10) as response:
                payload = response.read()
                return json.loads(payload) if payload else None
        except HTTPError as error:
            status = error.code
            error.close()
            raise ApiError(status, method, path) from None


def add_connection_arguments(parser: argparse.ArgumentParser, default_token="admin-token"):
    parser.add_argument("--url", default="https://localhost:8443")
    parser.add_argument("--token-file", type=Path, default=Path(".runtime/secrets") / default_token)
    parser.add_argument("--ca-file", type=Path, default=Path(".runtime/certs/ca.crt"))
    parser.add_argument("--cert-file", type=Path, help="Optional PEM client certificate for mTLS")
    parser.add_argument("--key-file", type=Path, help="Optional PEM private key for mTLS")


def client_from_args(args):
    return KramClient(args.url, args.token_file, args.ca_file, args.cert_file, args.key_file)
