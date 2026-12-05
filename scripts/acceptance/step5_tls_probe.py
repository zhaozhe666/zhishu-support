"""Verify the temporary HTTPS proxy certificate and host policy without changing system trust."""
import json
import os
from pathlib import Path
import socket
import ssl
import urllib.error
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
# Acceptance must never inherit a developer TLS session-key logging destination.
os.environ.pop('SSLKEYLOGFILE', None)


def main():
    tls = json.loads((ROOT/'target/step5/tls-public.json').read_text(encoding='utf-8'))
    origin = urllib.parse.urlparse(tls['origin'])
    assert origin.hostname == 'localhost' and origin.scheme == 'https'
    trusted = ssl.create_default_context(cafile=tls['caFile'])
    with socket.create_connection(('127.0.0.1', origin.port), timeout=5) as raw:
        with trusted.wrap_socket(raw, server_hostname='localhost') as channel:
            protocol, cipher = channel.version(), channel.cipher()[0]
    for context, hostname in [(ssl.create_default_context(), 'localhost'), (trusted, 'wrong-host.invalid')]:
        try:
            with socket.create_connection(('127.0.0.1', origin.port), timeout=5) as raw:
                with context.wrap_socket(raw, server_hostname=hostname):
                    raise AssertionError('Unexpected certificate acceptance')
        except ssl.SSLCertVerificationError:
            pass
    def get(path, host=None):
        request = urllib.request.Request(tls['origin']+path, headers={'Host': host} if host else {})
        try:
            response = urllib.request.urlopen(request, context=trusted, timeout=5)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            return response.status, response.read()
    assert get('/')[0] == 200
    status, body = get('/api/health')
    assert status == 200 and json.loads(body)['status'] == 'UP'
    assert get('/api/health', 'wrong-host.invalid')[0] == 421
    result = {'passed': 6, 'failed': 0, 'skipped': 0,
              'strictCustomCaAndHostname': True, 'defaultTrustRejected': True, 'wrongHostnameRejected': True,
              'tlsProtocol': protocol, 'cipher': cipher, 'spaStatus': 200, 'reverseProxyHealthStatus': 200,
              'untrustedHostStatus': 421, 'systemTrustModified': False,
              'browserTrustMode': tls['browserTrust']}
    (ROOT/'target/step5/tls-validation.json').write_text(json.dumps(result, indent=2), encoding='utf-8')
    print(json.dumps(result))


if __name__ == '__main__':
    main()
