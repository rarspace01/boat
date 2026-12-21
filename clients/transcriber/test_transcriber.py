import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlparse

import transcriber


class FakeBoat(BaseHTTPRequestHandler):
    jobs = []
    calls = []
    # the answers of /audio in turn: (status, body)
    audio = []

    def do_GET(self):
        url = urlparse(self.path)
        params = {k: v[0] for k, v in parse_qs(url.query).items()}
        FakeBoat.calls.append((url.path, params, b"", self.headers.get("Authorization")))
        status, body = FakeBoat.audio.pop(0) if FakeBoat.audio else (200, b"fLaC-sound")
        self.send_response(status)
        if status == 429:
            self.send_header("Retry-After", "7")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass

    def do_POST(self):
        url = urlparse(self.path)
        params = {k: v[0] for k, v in parse_qs(url.query).items()}
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        FakeBoat.calls.append((url.path, params, body, self.headers.get("Authorization")))
        if url.path.endswith("/claim"):
            if not FakeBoat.jobs:
                self.send_response(204)
                self.end_headers()
                return
            answer = json.dumps(FakeBoat.jobs.pop(0)).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)
        elif url.path.endswith("/result"):
            answer = json.dumps({"fileName": "Kebi.en.srt"}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)
        else:
            self.send_response(204)
            self.end_headers()


class TranscriberTest(unittest.TestCase):

    def setUp(self):
        FakeBoat.jobs = []
        FakeBoat.calls = []
        FakeBoat.audio = []
        self.server = HTTPServer(("127.0.0.1", 0), FakeBoat)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.boat = transcriber.Boat(f"http://127.0.0.1:{self.server.server_port}/", "whisper", "secret pw", "pc")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def test_srt(self):
        srt = transcriber.to_srt([(0.0, 1.5, " Hello."), (2.0, 2.0, "  "), (3661.2345, 3662.0, "There.")])
        self.assertEqual(srt, "1\n00:00:00,000 --> 00:00:01,500\nHello.\n\n2\n01:01:01,234 --> 01:01:02,000\nThere.\n")

    def test_client_name(self):
        self.assertEqual(transcriber.client_name("my pc (gpu)"), "my-pc--gpu-")
        self.assertEqual(transcriber.client_name(""), "client")

    def test_claims_transcribes_and_uploads(self):
        FakeBoat.jobs = [{"id": "j1", "relativePath": "Movies/Kebi/Kebi.mkv"}]
        decoded = []

        def decode(flac):
            decoded.append(flac)
            return "audio"

        def transcribe(audio, keep_going):
            self.assertEqual(audio, "audio")
            return "en", [(1.0, 2.0, "Hi.")]

        job = self.boat.claim()
        self.assertEqual(transcriber.work_on(self.boat, job, transcribe, decode), "Kebi.en.srt")
        self.assertIsNone(self.boat.claim())

        self.assertEqual(decoded, [b"fLaC-sound"])
        audio = [c for c in FakeBoat.calls if c[0].endswith("/audio")][0]
        self.assertEqual(audio[0], "/boat/api/transcription/j1/audio")
        self.assertEqual(audio[1], {"client": "pc"})
        self.assertTrue(audio[3].startswith("Basic "))
        result = [c for c in FakeBoat.calls if c[0].endswith("/result")][0]
        self.assertEqual(result[0], "/boat/api/transcription/j1/result")
        self.assertEqual(result[1], {"client": "pc", "language": "en"})
        self.assertIn(b"00:00:01,000 --> 00:00:02,000", result[2])
        self.assertTrue(result[3].startswith("Basic "))

    def test_reports_a_failure(self):
        def transcribe(audio, keep_going):
            raise RuntimeError("out of memory")

        transcriber.work_on(self.boat, {"id": "j2", "relativePath": "x.mkv"}, transcribe, lambda flac: "audio")

        fail = [c for c in FakeBoat.calls if c[0].endswith("/fail")][0]
        self.assertEqual(fail[1]["error"], "RuntimeError: out of memory")

    def test_waits_while_boat_is_busy(self):
        FakeBoat.audio = [(429, b"busy"), (429, b"busy"), (200, b"fLaC")]
        pauses = []

        self.assertEqual(self.boat.audio("j1", sleep=pauses.append), b"fLaC")
        self.assertEqual(pauses, [7, 7])

    def test_stops_when_the_video_is_no_longer_ours(self):
        FakeBoat.audio = [(409, b"no longer yours")]

        with self.assertRaises(transcriber.NotOurs):
            self.boat.audio("j1")

    def test_reports_a_video_boat_cant_read(self):
        FakeBoat.audio = [(422, b"Stream map 0:a:0 matches no streams.")]

        with self.assertRaises(RuntimeError) as raised:
            self.boat.audio("j1")
        self.assertIn("matches no streams", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
