#!/usr/bin/env bash
# contribute.sh of this folder for real: installs uv, Python and faster-whisper, transcribes with the smallest model,
# lets the client ask a fake boat for a video, and removes it all again. Needs the internet, takes about a minute.
set -euo pipefail
cd "$(dirname "$0")"
work=$(mktemp -d)
python3 - >"$work/boat.log" 2>&1 <<'PYTHON' &
from http.server import BaseHTTPRequestHandler, HTTPServer


class Boat(BaseHTTPRequestHandler):
    def do_POST(self):
        path = self.path.split("?")[0]
        print(path, flush=True)
        self.send_response(204 if path.endswith("/claim") else 409)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def log_message(self, *args):
        pass


HTTPServer(("127.0.0.1", 18099), Boat).serve_forever()
PYTHON
boat=$!
trap 'kill $boat' EXIT
sleep 1

export BOAT_HOME="$work/client" BOAT_SOURCE="file://$PWD" WHISPER_MODEL=tiny
# /bin/bash: the 3.2 of macOS, not a newer one of Homebrew
BOAT_URL=http://127.0.0.1:18099 BOAT_USER=whisper BOAT_PASSWORD=secret /bin/bash -c "$(curl -fsSL "$BOAT_SOURCE/contribute.sh")"
for _ in $(seq 30); do grep -q '/claim$' "$work/boat.log" && break; sleep 1; done
"$BOAT_HOME/contribute.sh" status
grep -q '/claim$' "$work/boat.log" || { echo "the client never asked for a video"; exit 1; }
"$BOAT_HOME/contribute.sh" stop
"$BOAT_HOME/contribute.sh" uninstall
[ ! -e "$BOAT_HOME" ] || { echo "$BOAT_HOME is still there"; exit 1; }
echo "ok"
