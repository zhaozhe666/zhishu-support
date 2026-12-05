"""Exercise current and archived legacy release artifacts without starting either application."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--candidate', type=Path, required=True)
    parser.add_argument('--legacy', type=Path, required=True)
    args = parser.parse_args()
    cases = [
        ('session-aware artifact', args.candidate, hashlib.sha256(args.candidate.read_bytes()).hexdigest(), 0, None),
        ('legacy artifact refused', args.legacy, hashlib.sha256(args.legacy.read_bytes()).hexdigest(), 2, 'UNSUPPORTED_AUTH_CONTRACT'),
        ('artifact integrity mismatch refused', args.candidate, '0' * 64, 2, 'ARTIFACT_HASH_MISMATCH'),
    ]
    results = []
    for name, path, digest, expected, reason in cases:
        result = subprocess.run([sys.executable, str(ROOT/'scripts/auth_release_guard.py'), '--candidate', str(path),
                                 '--expected-sha256', digest], cwd=ROOT, capture_output=True, text=True, check=False)
        evidence = json.loads(result.stdout)
        assert result.returncode == expected, name
        assert evidence.get('reason') == reason, name
        results.append({'name': name, **evidence})
    report = {'passed': len(results), 'failed': 0, 'skipped': 0, 'checks': results}
    destination = ROOT/'target/step5/release-guard-results.json'
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(report, indent=2), encoding='utf-8')
    print(json.dumps(report, ensure_ascii=False))


if __name__ == '__main__':
    main()
