"""Dedicated loopback HTTPS reverse proxy for §17 acceptance; never reads .env.

The private CA is verified by a Python TLS probe. Chromium can use the exact
leaf-SPKI exception recorded in tls-public.json in its disposable process; that
is deliberately reported as a scoped test exception, not OS/production trust.
"""
import argparse
import base64
import datetime as dt
import hashlib
import http.client
import ipaddress
import json
import os
import mimetypes
import ssl
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import unquote, urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

ROOT = Path(__file__).resolve().parents[2]
os.environ.pop('SSLKEYLOGFILE', None)
HOP_HEADERS = {'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization',
               'te', 'trailer', 'transfer-encoding', 'upgrade'}


def certificate_bundle(directory: Path, port: int):
    directory.mkdir(parents=True, exist_ok=True)
    now = dt.datetime.now(dt.timezone.utc)
    ca_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    ca_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'Zhishu isolated acceptance CA')])
    ca = (x509.CertificateBuilder().subject_name(ca_name).issuer_name(ca_name)
          .public_key(ca_key.public_key()).serial_number(x509.random_serial_number())
          .not_valid_before(now-dt.timedelta(minutes=5)).not_valid_after(now+dt.timedelta(days=2))
          .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
          .add_extension(x509.SubjectKeyIdentifier.from_public_key(ca_key.public_key()), critical=False)
          .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
          .add_extension(x509.KeyUsage(False, False, False, False, False, True, True, False, False), critical=True)
          .sign(ca_key, hashes.SHA256()))
    leaf_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    leaf_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'localhost')])
    leaf = (x509.CertificateBuilder().subject_name(leaf_name).issuer_name(ca_name)
            .public_key(leaf_key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now-dt.timedelta(minutes=5)).not_valid_after(now+dt.timedelta(days=1))
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(x509.SubjectKeyIdentifier.from_public_key(leaf_key.public_key()), critical=False)
            .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False)
            .add_extension(x509.SubjectAlternativeName([x509.DNSName('localhost'),
                                                       x509.IPAddress(ipaddress.ip_address('127.0.0.1'))]), critical=False)
            .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
            .add_extension(x509.KeyUsage(True, False, True, False, False, False, False, False, False), critical=True)
            .sign(ca_key, hashes.SHA256()))
    (directory/'ca.pem').write_bytes(ca.public_bytes(serialization.Encoding.PEM))
    (directory/'server.pem').write_bytes(leaf.public_bytes(serialization.Encoding.PEM)
                                        +ca.public_bytes(serialization.Encoding.PEM))
    (directory/'server-key.pem').write_bytes(leaf_key.private_bytes(serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    public_key = leaf_key.public_key().public_bytes(serialization.Encoding.DER,
                                                    serialization.PublicFormat.SubjectPublicKeyInfo)
    public = {'origin': f'https://localhost:{port}', 'caFile': str((directory/'ca.pem').resolve()),
              'leafSpkiSha256': base64.b64encode(hashlib.sha256(public_key).digest()).decode(),
              'leafSha256': leaf.fingerprint(hashes.SHA256()).hex(),
              'browserTrust': 'exact leaf-SPKI test exception; system trust is unchanged',
              'certificateExpires': leaf.not_valid_after_utc.isoformat()}
    (directory/'tls-public.json').write_text(json.dumps(public, indent=2), encoding='utf-8')
    return public


class Proxy(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    server_version = 'ZhishuAcceptanceProxy/1'

    def log_message(self, *_args):
        pass  # Never log Cookie, Authorization, request bodies, or credential-bearing URLs.

    def answer(self, status, body=b'', content_type='text/plain; charset=utf-8'):
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        if self.command != 'HEAD':
            self.wfile.write(body)

    def handle_request(self):
        if self.headers.get('Host') not in self.server.allowed_hosts:
            self.answer(421, b'Unexpected host')
            return
        parsed = urlsplit(self.path)
        if parsed.scheme or parsed.netloc:
            self.answer(400, b'Origin-form paths required')
            return
        if parsed.path == '/api' or parsed.path.startswith('/api/'):
            self.proxy_request()
            return
        if self.command not in ('GET', 'HEAD'):
            self.answer(405, b'Method not allowed')
            return
        candidate = (self.server.dist/unquote(parsed.path).lstrip('/')).resolve()
        if not candidate.is_relative_to(self.server.dist):
            self.answer(403, b'Path forbidden')
            return
        if not candidate.is_file():
            candidate = self.server.dist/'index.html'
        body = candidate.read_bytes()
        self.answer(200, body, mimetypes.guess_type(candidate.name)[0] or 'application/octet-stream')

    def proxy_request(self):
        connection_tokens = {part.strip().lower() for part in self.headers.get('Connection', '').split(',')}
        excluded = HOP_HEADERS | connection_tokens | {'host', 'forwarded', 'x-forwarded-for',
                                                     'x-forwarded-host', 'x-forwarded-proto', 'x-forwarded-port'}
        headers = {name:value for name,value in self.headers.items()
                   if name.lower() not in excluded and not name.lower().startswith('x-forwarded-')}
        headers['Host'] = f'127.0.0.1:{self.server.upstream_port}'
        headers['X-Forwarded-Proto'] = 'https'
        headers['X-Forwarded-Host'] = self.headers['Host']
        headers['X-Forwarded-Port'] = str(self.server.server_port)
        headers['X-Forwarded-For'] = self.client_address[0]
        try:
            length = int(self.headers.get('Content-Length', '0'))
        except ValueError:
            self.answer(400, b'Invalid content length')
            return
        if self.headers.get('Transfer-Encoding') or not 0 <= length <= 12*1024*1024:
            self.answer(413, b'Unsupported request body')
            return
        body = self.rfile.read(length) if length else None
        connection = http.client.HTTPConnection('127.0.0.1', self.server.upstream_port, timeout=35)
        try:
            connection.request(self.command, self.path, body=body, headers=headers)
            response = connection.getresponse()
            response_body = response.read()
            self.send_response(response.status)
            for name,value in response.getheaders():
                if name.lower() not in HOP_HEADERS | {'content-length', 'server', 'date'}:
                    self.send_header(name,value)  # Preserve separate Set-Cookie lines.
            self.send_header('Content-Length', str(len(response_body)))
            self.end_headers()
            if self.command != 'HEAD':
                self.wfile.write(response_body)
        except (OSError, http.client.HTTPException):
            self.answer(502, b'{"code":"UPSTREAM_UNAVAILABLE","detail":"Isolated upstream unavailable"}',
                        'application/problem+json')
        finally:
            connection.close()

    do_GET = do_HEAD = do_POST = do_PUT = do_PATCH = do_DELETE = do_OPTIONS = handle_request


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--port', type=int, default=5443)
    parser.add_argument('--upstream-port', type=int, default=18084)
    parser.add_argument('--artifacts', type=Path, default=ROOT/'target'/'step5')
    parser.add_argument('--dist', type=Path, default=ROOT/'frontend'/'dist')
    parser.add_argument('--prepare-only', action='store_true')
    args = parser.parse_args()
    dist = args.dist.resolve()
    if not (dist/'index.html').is_file():
        raise SystemExit('Build the frontend before launching the isolated HTTPS proxy')
    public = certificate_bundle(args.artifacts.resolve(), args.port)
    if args.prepare_only:
        print(json.dumps(public), flush=True)
        return
    server = ThreadingHTTPServer(('127.0.0.1', args.port), Proxy)
    server.dist = dist
    server.upstream_port = args.upstream_port
    server.allowed_hosts = {f'localhost:{args.port}', f'127.0.0.1:{args.port}'}
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.minimum_version = ssl.TLSVersion.TLSv1_2
    tls.load_cert_chain(str(args.artifacts/'server.pem'), str(args.artifacts/'server-key.pem'))
    server.socket = tls.wrap_socket(server.socket, server_side=True)
    print('HTTPS_PROXY_READY '+public['origin'], flush=True)
    try:
        server.serve_forever(poll_interval=0.2)
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == '__main__':
    main()
