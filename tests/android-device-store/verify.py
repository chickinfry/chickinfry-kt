"""Run the generated SDK against a loopback peer on a dedicated Android emulator."""

import datetime as dt
import json
import re
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

adb, serial, apk = sys.argv[1:]
package = "com.chickinfry.offlinecheck"
observed = []
session = {
    "access_token": "a" * 43,
    "refresh_token": "b" * 43,
    "expires_at": (dt.datetime.now(dt.timezone.utc) + dt.timedelta(hours=1)).isoformat(),
    "refresh_expires_at": "2030-01-01T00:00:00Z",
    "user_id": "0d136fc6-d495-476e-bb3f-9aab99b441e4",
    "session_id": "69603906-2d38-415d-9920-f874102551f6",
    "email_verified": True,
}
expected = [
    "/auth.signup", "/auth.send_verification_email", "/auth.verify_email",
    "/probe.read", "/auth.signup", "/auth.signup", "/auth.logout",
]
attempts = [
    "00000000-0000-4000-8000-000000000001",
    "00000000-0000-4000-8000-000000000002",
    "00000000-0000-4000-8000-000000000003",
]


class Peer(BaseHTTPRequestHandler):
    def do_POST(self):
        observed.append(self.path)
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        bearer = self.headers.get("Authorization")
        if self.path == "/auth.signup" and body == {
            "email": "fixture@example.test", "password": "fixture password"
        }:
            output = {"accepted": True, "attempt": attempts[observed.count("/auth.signup") - 1]}
        elif self.path == "/auth.send_verification_email" and body == {"attempt": attempts[0]}:
            output = {"accepted": True}
        elif self.path == "/auth.verify_email" and body == {"attempt": attempts[0], "code": "123456"}:
            output = session
        elif bearer == "Bearer " + session["access_token"] and body == {}:
            if self.path == "/probe.read":
                output = {"value": "saved"}
            elif self.path == "/auth.logout":
                output = {"status": "ok"}
            else:
                self.send_error(400)
                return
        else:
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(output).encode())

    def log_message(self, *_):
        pass


def device(*args):
    return subprocess.run(
        [adb, "-s", serial, *args], check=True, text=True,
        stdout=subprocess.PIPE, timeout=90,
    ).stdout


def instrument(phase, origin):
    output = device("shell", "am", "instrument", "-w", "-r", "-e", "phase", phase,
                    "-e", "origin", origin, package + "/.OfflineCheck")
    print(output, end="", flush=True)
    match = re.search(r"^INSTRUMENTATION_RESULT: pid=(\d+)$", output, re.MULTILINE)
    if not match or f"PASS {phase}" not in output or "INSTRUMENTATION_CODE: -1" not in output:
        raise RuntimeError(f"Android verification failed in {phase}; observed requests: {observed}")
    return match.group(1)


def main():
    if not serial.startswith("emulator-"):
        raise ValueError("Use a dedicated Android emulator")
    device("install", apk)
    try:
        with ThreadingHTTPServer(("127.0.0.1", 0), Peer) as peer:
            port = peer.server_port
            endpoint = f"tcp:{port}"
            origin = f"http://127.0.0.1:{port}"
            device("reverse", "--no-rebind", endpoint, endpoint)
            thread = threading.Thread(target=peer.serve_forever)
            thread.start()
            try:
                pids = []
                for phase in ("signup", "resume", "start-two", "logout"):
                    device("shell", "am", "force-stop", package)
                    pids.append(instrument(phase, origin))
            finally:
                peer.shutdown()
                thread.join()
                device("reverse", "--remove", endpoint)
        device("shell", "am", "force-stop", package)
        pids.append(instrument("disconnected", origin))
        if len(set(pids)) != len(pids) or observed != expected:
            raise RuntimeError(f"Invalid process or request observations: {observed}")
        print(f"Observed requests: {observed}")
    finally:
        device("uninstall", package)


if __name__ == "__main__":
    main()
