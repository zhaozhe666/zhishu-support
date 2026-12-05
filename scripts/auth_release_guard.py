"""Fail closed before deploying a candidate that cannot honor persisted auth sessions.

Used for both upgrade and rollback. Only checks the supplied local artifact; never
connects to a database or reads deployment secrets. Operators must pin its SHA-256.
"""
import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path

CONTRACT = 'session-v1'
REQUIRED = (
    'com/zhishu/support/auth/service/AuthSessionAuthenticationService.class',
    'com/zhishu/support/auth/persistence/AuthSessionPersistence.class',
    'com/zhishu/support/auth/security/JwtAuthenticationFilter.class',
    'db/migration/V13__create_auth_sessions.sql',
)


def inspect_candidate(candidate, expected_sha256):
    path = Path(candidate).resolve(strict=True)
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    result = {'artifact': path.name, 'sha256': digest, 'allowed': False}
    if digest.lower() != expected_sha256.lower():
        return result | {'reason': 'ARTIFACT_HASH_MISMATCH'}
    try:
        with zipfile.ZipFile(path) as archive:
            manifest = archive.read('META-INF/MANIFEST.MF').decode('utf-8').replace('\r\n', '\n').replace('\n ', '')
            entries = dict(line.split(': ', 1) for line in manifest.splitlines() if ': ' in line)
            if entries.get('Zhishu-Auth-Contract') != CONTRACT:
                return result | {'reason': 'UNSUPPORTED_AUTH_CONTRACT'}
            names = set(archive.namelist())
            if any('BOOT-INF/classes/' + name not in names for name in REQUIRED):
                return result | {'reason': 'MISSING_SESSION_ENFORCEMENT'}
    except (KeyError, zipfile.BadZipFile, UnicodeDecodeError):
        return result | {'reason': 'INVALID_ARTIFACT'}
    return result | {'allowed': True, 'authContract': CONTRACT}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--candidate', required=True)
    parser.add_argument('--expected-sha256', required=True,
                        help='SHA-256 from the approved build record, not a value taken from an unknown candidate')
    args = parser.parse_args()
    try:
        result = inspect_candidate(args.candidate, args.expected_sha256)
    except (OSError, ValueError):
        result = {'allowed': False, 'reason': 'ARTIFACT_UNREADABLE'}
    print(json.dumps(result, ensure_ascii=False, sort_keys=True))
    return 0 if result['allowed'] else 2


if __name__ == '__main__':
    sys.exit(main())
