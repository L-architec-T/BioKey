"""Runs the real pcbu_auth binary against a throwaway configuration, for UnlockCastSessionTest.

Everything it reads as root (paired devices, settings, passwd, shadow) is replaced by files made up
here, inside a private user + mount namespace: neither this computer's BioKey configuration nor its
accounts are read. Multicast needs a card and no firewall in the way: cast_tests.sh runs the tests
in a network namespace of their own.

Usage: run_real_pcbu_auth.py PCBU_AUTH PORT DEVICE_ID ENC_KEY PASSWORD_KEY
Exit code 0 means pcbu_auth got the password key, decrypted the password and accepted it.
"""
import json
import os
import signal
import subprocess
import sys
import tempfile

import pcbu_crypto_ref as ref

binary, port, device_id, enc_key, password_key = sys.argv[1:]
signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))  # so that the files below go away
USER, PASSWORD = "biokeytest", "correct horse"

with tempfile.TemporaryDirectory() as tmp:
    conf = os.path.join(tmp, "conf")
    os.mkdir(conf)
    device = {
        "id": device_id, "pairingMethod": "UDP", "deviceName": "test", "userName": USER,
        "passwordEnc": ref.hex_encode(ref.encrypt_simple(PASSWORD.encode(), password_key)),
        "encryptionKey": enc_key, "ipAddress": "", "bluetoothAddress": "", "cloudToken": "",
        "tcpPort": 0, "udpPort": 43999, "udpManualPort": 43998, "macroStepsJson": "",
    }
    settings = {
        "accentColor": "", "clientConnectRetries": 2, "clientConnectTimeout": 5, "clientSocketTimeout": 120,
        "installedVersion": "", "language": "en", "lockListenPort": 43298, "machineID": "test",
        "pairingDiscoveryPort": 43297, "pairingServerPort": 43295, "serverIP": "auto", "serverMAC": "",
        "unixSetPasswordPAM": False, "unlockServerPort": int(port), "winForceDefaultCredProv": False,
        "winHidePasswordField": False, "winUnlockBehavior": "",
    }
    digest = subprocess.run(["openssl", "passwd", "-6", PASSWORD], capture_output=True, text=True, check=True).stdout.strip()
    files = {
        "conf/paired_devices.json": json.dumps([device]),
        "conf/app_settings.json": json.dumps(settings),
        "passwd": f"root:x:0:0:root:/root:/bin/sh\n{USER}:x:1000:1000::/tmp:/bin/sh\n",
        "shadow": f"{USER}:{digest}:19000:0:99999:7:::\n",
    }
    for name, content in files.items():
        with open(os.path.join(tmp, name), "w") as f:
            f.write(content)
    done = subprocess.run([
        "bwrap", "--unshare-user", "--uid", "0", "--gid", "0", "--ro-bind", "/", "/", "--dev", "/dev", "--dir", "/dev/input/by-path", "--proc", "/proc",
        "--tmpfs", "/run", "--bind", conf, "/etc/pc-bio-unlock", "--ro-bind", f"{tmp}/passwd", "/etc/passwd",
        "--ro-bind", f"{tmp}/shadow", "/etc/shadow", "--die-with-parent", binary, USER,
    ])
    log = os.path.join(conf, "module.log")
    if os.path.exists(log):
        print(open(log).read())
    print("EXIT", done.returncode)
    sys.exit(0 if done.returncode == 0 else 1)
