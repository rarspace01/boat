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

# a synthesized sentence between silence, with the engine the script chose (MLX on an Apple chip with a gpu)
speech="$PWD/test_speech.mp3"
device=$(sed -n 's/.* loading [^ ]* on \([a-z]*\).*/\1/p' "$BOAT_HOME/transcriber.log" | head -n 1)
if [ "$(uname -s)" = Darwin ] && [ "$device" != mlx ]; then
    echo "warning: MLX wasn't used on this machine but $device: $(tail -n 1 "$BOAT_HOME/test.log")"
fi
(cd "$BOAT_HOME" && WHISPER_DEVICE=$device HF_HOME="$BOAT_HOME/models" venv/bin/python - "$speech" <<'PYTHON'
import io
import os
import sys
import threading
import time

import av
import numpy

import transcriber


def as_flac(path):
    """The sound of the file as boat sends it: 16 kHz mono FLAC."""
    flac = io.BytesIO()
    with av.open(path) as source, av.open(flac, "w", format="flac") as target:
        stream = target.add_stream("flac", rate=transcriber.SAMPLING_RATE, layout="mono")
        resampler = av.AudioResampler(format="s16", layout="mono", rate=transcriber.SAMPLING_RATE)
        for frame in [*source.decode(audio=0), None]:
            for resampled in resampler.resample(frame):
                target.mux(stream.encode(resampled))
        target.mux(stream.encode(None))
    return flac.getvalue()


speech = transcriber.decode_audio(as_flac(sys.argv[1]))
silence = numpy.zeros(20 * transcriber.SAMPLING_RATE, dtype="float32")
whisper = transcriber.load_whisper()
result = []


def work():
    result.append(whisper.detect(whisper.prepare(speech)))
    started = time.monotonic()
    if hasattr(whisper, "batch"):
        # as on a gpu
        whisper.batch = 4
        result.append(whisper.transcribe(whisper.prepare(numpy.concatenate([silence, speech, silence])), "en", lambda: True))
        whisper.batch = 1
    result.append(whisper.transcribe(whisper.prepare(numpy.concatenate([silence, speech, silence])), "en", lambda: True))
    print(whisper.device, f"{time.monotonic() - started:.1f} s")


# in another thread than the one which loaded the model, as the client does
thread = threading.Thread(target=work)
thread.start()
thread.join()
heard, *transcripts = result
print(transcriber.heard_text(heard))
assert heard[0][0] == "en"
for segments in transcripts:
    print(transcriber.to_srt(segments))
    assert "forest" in " ".join(text for _, _, text in segments).lower()
    assert 18 < segments[0][0] < 23, "the subtitle doesn't start with the speech"
# as in contribute.sh: MLX can abort while Python exits
sys.stdout.flush()
os._exit(0)
PYTHON
)
"$BOAT_HOME/contribute.sh" uninstall
[ ! -e "$BOAT_HOME" ] || { echo "$BOAT_HOME is still there"; exit 1; }
echo "ok"
