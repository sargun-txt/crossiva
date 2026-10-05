#!/usr/bin/env python3
"""Reproducible standalone Mac checks, including isolated synthetic Keychain migration."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument('--skip-signing-fixtures', action='store_true')
args = parser.parse_args()
files = '''TransferSecurityPolicy TcpFrameProtocol CapabilityNegotiation BleControlProtocol CloudPairingAuth FirebaseRegion UpdatePolicy UpdateStager CodeSignatureVerifier OTPDeliveryPolicy OTPSourceDiagnostics ClipboardItem ClipboardHistoryClassification BLEDeviceIdentity SecureIdentityMigration KeychainHelper LegacyDefaultsMigration TrustStateMachine CrossivaError CrossivaLog ActiveClientTracker TransferLifecycle PeerTransportCoordinator'''.split()
with tempfile.TemporaryDirectory(prefix='crossiva-policy-') as directory:
    executable = Path(directory) / 'policy-tests'
    command = ['swiftc', '-swift-version', '5', '-default-isolation', 'MainActor', '-module-cache-path', str(Path(directory) / 'module-cache')]
    command += [str(ROOT / 'mac/Crossiva' / (file + '.swift')) for file in files]
    command += [str(p) for p in sorted((ROOT / 'mac/PolicyTests').glob('*.swift'))]
    command += ['-o', str(executable)]
    subprocess.run(command, cwd=ROOT, check=True)
    environment = os.environ.copy()
    if args.skip_signing_fixtures: environment['CROSSIVA_SKIP_SIGNING_FIXTURES'] = '1'
    subprocess.run([str(executable)], cwd=ROOT, env=environment, check=True)
