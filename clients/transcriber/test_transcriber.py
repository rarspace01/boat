import gc
import json
import threading
import unittest
from unittest import mock
import weakref
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlparse

import transcriber


class FakeBoat(BaseHTTPRequestHandler):
    jobs = []
    calls = []
    # the answers of /audio in turn: (status, body); status "cut" sends a part of the body and breaks off
    audio = []
    # the statuses of the next POSTs in turn, before the usual answer
    posts = []

    def do_GET(self):
        if urlparse(self.path).path.endswith("/queue"):
            FakeBoat.calls.append((urlparse(self.path).path, {}, b"", self.headers.get("Authorization")))
            return self.do_queue()
        url = urlparse(self.path)
        params = {k: v[0] for k, v in parse_qs(url.query).items()}
        FakeBoat.calls.append((url.path, params, b"", self.headers.get("Authorization")))
        status, body = FakeBoat.audio.pop(0) if FakeBoat.audio else (200, b"fLaC-sound")
        if status == "cut":
            self.send_response(200)
            self.send_header("Content-Length", str(len(body) * 2))
            self.end_headers()
            self.wfile.write(body)
            self.close_connection = True
            return
        self.send_response(status)
        if status == 429:
            self.send_header("Retry-After", "7")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass

    def do_queue(self):
        answer = json.dumps({"waiting": 2}).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(answer)))
        self.end_headers()
        self.wfile.write(answer)

    def do_POST(self):
        url = urlparse(self.path)
        params = {k: v[0] for k, v in parse_qs(url.query).items()}
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        FakeBoat.calls.append((url.path, params, body, self.headers.get("Authorization")))
        if FakeBoat.posts:
            status = FakeBoat.posts.pop(0)
            answer = b"boat is starting"
            self.send_response(status)
            self.send_header("Content-Length", str(len(answer)))
            self.end_headers()
            self.wfile.write(answer)
            return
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


class FakeWhisper:
    model_name = "small"

    def __init__(self, heard=("en", 0.97, "en 97 %"), segments=None, error=None):
        self.heard = heard
        self.segments = segments or [(1.0, 2.0, "Hi.")]
        self.error = error
        self.transcribed = []

    def detect(self, audio):
        return self.heard

    def transcribe(self, audio, language, keep_going):
        if self.error:
            raise self.error
        self.transcribed.append((audio, language))
        return self.segments


class TranscriberTest(unittest.TestCase):

    def setUp(self):
        FakeBoat.jobs = []
        FakeBoat.calls = []
        FakeBoat.audio = []
        FakeBoat.posts = []
        self.server = HTTPServer(("127.0.0.1", 0), FakeBoat)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.boat = transcriber.Boat(f"http://127.0.0.1:{self.server.server_port}/", "whisper", "secret pw", "pc")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def test_srt(self):
        srt = transcriber.to_srt([(0.0, 1.5, " Hello."), (2.0, 2.0, "  "), (3661.2345, 3662.0, "There.")])
        self.assertEqual(srt, "1\n00:00:00,000 --> 00:00:01,500\nHello.\n\n2\n01:01:01,234 --> 01:01:02,000\nThere.\n")

    def test_asks_how_many_videos_wait_without_taking_one(self):
        self.assertEqual(2, self.boat.waiting())
        self.assertEqual(["/boat/api/transcription/queue"], [call[0] for call in FakeBoat.calls])

    def test_client_name(self):
        self.assertEqual(transcriber.client_name("my pc (gpu)"), "my-pc--gpu-")
        self.assertEqual(transcriber.client_name(""), "client")

    def test_claims_transcribes_and_uploads(self):
        FakeBoat.jobs = [{"id": "j1", "relativePath": "Movies/Kebi/Kebi.mkv", "languages": ["en"]}]
        decoded = []
        whisper = FakeWhisper()

        def decode(flac):
            decoded.append(flac)
            return "audio"

        job = self.boat.claim()
        self.assertEqual(transcriber.work_on(self.boat, job, whisper, decode), "Kebi.en.srt")
        self.assertEqual(whisper.transcribed, [("audio", "en")])
        self.assertIsNone(self.boat.claim())

        self.assertEqual(decoded, [b"fLaC-sound"])
        audio = [c for c in FakeBoat.calls if c[0].endswith("/audio")][0]
        self.assertEqual(audio[0], "/boat/api/transcription/j1/audio")
        self.assertEqual(audio[1], {"client": "pc"})
        self.assertTrue(audio[3].startswith("Basic "))
        result = [c for c in FakeBoat.calls if c[0].endswith("/result")][0]
        self.assertEqual(result[0], "/boat/api/transcription/j1/result")
        self.assertEqual(result[1], {"client": "pc", "language": "en", "probability": "0.970", "model": "small"})
        self.assertIn(b"00:00:01,000 --> 00:00:02,000", result[2])
        self.assertTrue(result[3].startswith("Basic "))

    def test_reports_a_failure(self):
        whisper = FakeWhisper(error=RuntimeError("out of memory"))

        transcriber.work_on(self.boat, {"id": "j2", "relativePath": "x.mkv", "languages": ["en"]}, whisper, lambda flac: "audio")

        fail = [c for c in FakeBoat.calls if c[0].endswith("/fail")][0]
        self.assertEqual(fail[1]["error"], "RuntimeError: out of memory")

    def test_skips_a_video_in_another_language(self):
        whisper = FakeWhisper(heard=("ja", 0.95, "ja 95 %, en 2 %"))

        self.assertIsNone(transcriber.work_on(self.boat, {"id": "j3", "relativePath": "x.mkv", "languages": ["en", "de"]}, whisper, lambda flac: "audio"))

        self.assertEqual(whisper.transcribed, [])
        skip = [c for c in FakeBoat.calls if c[0].endswith("/skip")][0]
        self.assertEqual(skip[0], "/boat/api/transcription/j3/skip")
        self.assertEqual(skip[1], {"client": "pc", "language": "ja", "probability": "0.950", "model": "small"})
        self.assertEqual([c for c in FakeBoat.calls if c[0].endswith("/result")], [])

    def test_skips_a_video_without_speech_or_of_an_unsure_language(self):
        for heard, reason in [((None, 0.0, "no speech"), "no speech found"),
                              (("en", 0.4, "en 40 %, ja 35 %"), "not sure which language it speaks (en 40 %, ja 35 %)")]:
            FakeBoat.calls = []
            whisper = FakeWhisper(heard=heard)

            transcriber.work_on(self.boat, {"id": "j4", "relativePath": "x.mkv", "languages": ["en"]}, whisper, lambda flac: "audio")

            self.assertEqual(whisper.transcribed, [])
            skip = [c for c in FakeBoat.calls if c[0].endswith("/skip")][0]
            self.assertEqual(skip[1], {"client": "pc", "reason": reason})

    def test_transcribes_any_language_for_a_boat_which_names_none(self):
        whisper = FakeWhisper(heard=("ja", 0.95, "ja 95 %"))

        transcriber.work_on(self.boat, {"id": "j5", "relativePath": "x.mkv"}, whisper, lambda flac: "audio")

        self.assertEqual(whisper.transcribed, [("audio", "ja")])

    def test_spreads_the_stretches_over_the_speech(self):
        size = transcriber.WINDOW_SAMPLES
        self.assertEqual(transcriber.windows(0), [])
        self.assertEqual(transcriber.windows(size // 2), [(0, size // 2)])
        self.assertEqual(transcriber.windows(2 * size + 10), [(0, size), (size + 10, 2 * size + 10)])
        spread = transcriber.windows(100 * size)
        self.assertEqual(len(spread), 5)
        self.assertEqual(spread[0], (0, size))
        self.assertEqual(spread[-1], (99 * size, 100 * size))

    def test_takes_the_language_most_heard(self):
        # an English song at the start, Japanese after
        language, probability, text = transcriber.spoken_language(
            [[("en", 0.9), ("ja", 0.1)], [("ja", 0.95), ("en", 0.05)], [("ja", 0.9), ("zh", 0.1)]])
        self.assertEqual(language, "ja")
        self.assertAlmostEqual(probability, 0.65)
        self.assertEqual(text, "ja 65 %, en 32 %, zh 3 %")
        self.assertEqual(transcriber.spoken_language([]), (None, 0.0, "no speech"))

    def calls_to(self, end):
        return [c for c in FakeBoat.calls if c[0].endswith(end)]

    def test_keeps_the_video_and_the_transcript_while_boat_restarts(self):
        # the sound breaks off and boat answers 503 twice; then the upload meets a restart too
        FakeBoat.audio = [("cut", b"fLaC-half"), (503, b"starting"), (503, b"starting"), (200, b"fLaC-sound")]
        FakeBoat.posts = [502, 503]
        pauses = []
        whisper = FakeWhisper()

        file_name = transcriber.work_on(self.boat, {"id": "j6", "relativePath": "x.mkv", "languages": ["en"]}, whisper,
                                        lambda flac: flac, sleep=pauses.append)

        self.assertEqual(file_name, "Kebi.en.srt")
        self.assertEqual(whisper.transcribed, [(b"fLaC-sound", "en")])
        self.assertEqual(len(self.calls_to("/audio")), 4)
        self.assertEqual(len(self.calls_to("/result")), 3)
        self.assertEqual(self.calls_to("/fail"), [])
        self.assertEqual(pauses, [transcriber.RETRY_PAUSE_SECONDS] * 5)

    def test_gives_up_on_a_video_when_boat_stays_away_and_goes_on(self):
        # nothing listens on the port any more
        self.server.shutdown()
        self.server.server_close()
        now = [0.0]

        def sleep(seconds):
            now[0] += seconds

        whisper = FakeWhisper()
        result = transcriber.work_on(self.boat, {"id": "j7", "relativePath": "x.mkv", "languages": ["en"]}, whisper,
                                     lambda flac: flac, sleep=sleep, clock=lambda: now[0])

        self.assertIsNone(result)
        self.assertEqual(whisper.transcribed, [])
        self.assertGreaterEqual(now[0], transcriber.RETRY_SECONDS)
        # restarted for tearDown
        self.server = HTTPServer(("127.0.0.1", 0), FakeBoat)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def test_tells_boat_of_a_restart_in_one_line(self):
        FakeBoat.posts = [503]

        with self.assertRaises(transcriber.BoatUnavailable) as raised:
            self.boat.claim()
        self.assertEqual(str(raised.exception), "claim: boat answers HTTP 503 (boat is starting)")

    def test_goes_on_after_a_video_went_wrong(self):
        FakeBoat.jobs = [{"id": "j8", "relativePath": "x.mkv", "languages": ["en"]}]
        rounds = []

        class Broken:
            def detect(self, audio):
                raise AssertionError("not expected")

        def running():
            rounds.append(1)
            return len(rounds) <= 2

        original = transcriber.work_on
        transcriber.work_on = lambda *args, **kwargs: (_ for _ in ()).throw(RuntimeError("unexpected"))
        try:
            transcriber.run(self.boat, Broken(), 0, running)
        finally:
            transcriber.work_on = original
        self.assertEqual(len(rounds), 3)

    def paths(self):
        return [c[0].rsplit("/", 2)[-2] + "/" + c[0].rsplit("/", 1)[-1] for c in FakeBoat.calls]

    def test_fetches_the_sound_of_the_next_video_while_transcribing(self):
        FakeBoat.jobs = [{"id": "j1", "relativePath": "Movies/Kebi/Kebi.mkv", "languages": ["en"]},
                         {"id": "j2", "relativePath": "Movies/Dobi/Dobi.mkv", "languages": ["en"]}]
        whisper = FakeWhisper()
        transcribe = whisper.transcribe

        def slow(audio, language, keep_going):
            # the first video is transcribed until the sound of the next one is there
            for _ in range(500):
                if audio != "j1" or "j2/audio" in self.paths():
                    break
                threading.Event().wait(0.01)
            return transcribe(audio, language, keep_going)

        whisper.transcribe = slow
        sounds = iter(["j1", "j2"])
        transcriber.run(self.boat, whisper, 0, lambda: len(whisper.transcribed) < 2, lambda flac: next(sounds), prefetch=True)

        self.assertEqual(whisper.transcribed, [("j1", "en"), ("j2", "en")])
        paths = self.paths()
        self.assertLess(paths.index("j2/audio"), paths.index("j1/result"))
        self.assertIn("j2/result", paths)

    def test_fetches_the_next_sound_only_after_a_video_without_prefetch(self):
        FakeBoat.jobs = [{"id": "j1", "relativePath": "a.mkv", "languages": ["en"]},
                         {"id": "j2", "relativePath": "b.mkv", "languages": ["en"]}]
        whisper = FakeWhisper()
        transcriber.run(self.boat, whisper, 0, lambda: len(whisper.transcribed) < 2, lambda flac: "audio")

        paths = self.paths()
        self.assertLess(paths.index("j1/result"), paths.index("j2/audio"))

    def sounds_alive_at_each_video(self, prefetch, broken=False):
        """How many sounds are in memory as each of 5 videos is transcribed, without the help of the garbage collector."""
        class Sound:
            pass

        FakeBoat.jobs = [{"id": f"j{i}", "relativePath": f"{i}.mkv", "languages": ["en"]} for i in range(5)]
        sounds, alive = [], []

        def decode(flac):
            sound = Sound()
            sounds.append(weakref.ref(sound))
            alive.append(sum(ref() is not None for ref in sounds))
            if broken:
                raise RuntimeError("no audio")
            return sound

        class Whisper(FakeWhisper):
            def transcribe(self, audio, language, keep_going):
                return self.segments

        gc.collect()
        gc.disable()
        try:
            transcriber.run(self.boat, Whisper(), 0, lambda: len(sounds) < 5, decode, prefetch=prefetch)
        finally:
            gc.enable()
        self.assertEqual(len(sounds), 5)
        return alive

    def test_ends_once_boat_had_no_video_a_few_times(self):
        boat = mock.Mock(claim=mock.Mock(return_value=None))
        transcriber.run(boat, None, 0, lambda: True, idle_attempts=3)
        self.assertEqual(3, boat.claim.call_count)

    def test_ends_after_that_long_without_reaching_boat(self):
        down = transcriber.BoatUnavailable("down")
        # the failure in between starts the count of the empty answers again
        boat = mock.Mock(claim=mock.Mock(side_effect=[None, None, down, None, None, down, down]))
        times = iter([0, 100, 100, 200, 400])
        transcriber.run(boat, None, 0, lambda: True, idle_attempts=3, unreachable_seconds=300, clock=lambda: next(times))
        self.assertEqual(7, boat.claim.call_count)

    def test_lets_go_of_the_sound_of_a_video_once_done(self):
        self.assertEqual(self.sounds_alive_at_each_video(prefetch=False), [1] * 5)
        # the one being transcribed and the next one
        self.assertLessEqual(max(self.sounds_alive_at_each_video(prefetch=True)), 2)

    def test_lets_go_of_the_sound_of_a_video_which_failed(self):
        # not assertLogs: it keeps the tracebacks, which hold the sound
        transcriber.log.disabled = True
        try:
            self.assertEqual(self.sounds_alive_at_each_video(prefetch=False, broken=True), [1] * 5)
        finally:
            transcriber.log.disabled = False

    def test_leaves_the_next_video_to_boat_when_stopped(self):
        FakeBoat.jobs = [{"id": "j1", "relativePath": "a.mkv", "languages": ["en"]},
                         {"id": "j2", "relativePath": "Movies/Dobi/Dobi.mkv", "languages": ["en"]}]
        whisper = FakeWhisper()
        transcribe = whisper.transcribe

        def slow(audio, language, keep_going):
            for _ in range(500):
                if "j2/audio" in self.paths():
                    break
                threading.Event().wait(0.01)
            return transcribe(audio, language, keep_going)

        whisper.transcribe = slow
        with self.assertLogs(transcriber.log, "INFO") as logs:
            transcriber.run(self.boat, whisper, 0, lambda: not whisper.transcribed, lambda flac: "audio", prefetch=True)

        self.assertEqual(len(whisper.transcribed), 1)
        self.assertNotIn("j2/result", self.paths())
        self.assertNotIn("j2/fail", self.paths())
        self.assertIn("stopped, Movies/Dobi/Dobi.mkv is left to another client", "\n".join(logs.output))

    def test_tells_why_it_takes_the_cpu(self):
        self.assertEqual(transcriber.auto_device(lambda: 1), "cuda")
        with self.assertLogs(transcriber.log, "INFO") as logs:
            self.assertEqual(transcriber.auto_device(lambda: 0), "cpu")
            self.assertEqual(transcriber.auto_device(lambda: (_ for _ in ()).throw(RuntimeError("no CUDA driver"))), "cpu")
        self.assertIn("sees no gpu", logs.output[0])
        self.assertIn("no CUDA driver", logs.output[1])

    def test_runs_a_client_on_each_gpu(self):
        self.assertEqual(transcriber.gpu_clients("pc", "cpu", 0, None), [("pc", 0)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 1, None), [("pc", 0)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 2, None), [("pc-gpu0", 0), ("pc-gpu1", 1)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 4, "2"), [("pc-gpu0", 0), ("pc-gpu1", 1)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 2, "1"), [("pc", 0)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 2, "8"), [("pc-gpu0", 0), ("pc-gpu1", 1)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 2, "all"), [("pc-gpu0", 0), ("pc-gpu1", 1)])
        self.assertEqual(transcriber.gpu_clients("pc", "cuda", 0, None), [("pc", 0)])

    def test_groups_the_speech_for_mlx(self):
        chunks = [{"start": 10, "end": 50}, {"start": 60, "end": 130}, {"start": 200, "end": 210}]
        self.assertEqual(transcriber.speech_groups(chunks, 100), [chunks[:2], chunks[2:]])
        self.assertEqual(transcriber.speech_groups(chunks, 1000), [chunks])
        self.assertEqual(transcriber.speech_groups([], 100), [])

    def test_names_the_mlx_models(self):
        self.assertEqual(transcriber.mlx_repository("large-v3-turbo"), "mlx-community/whisper-large-v3-turbo")
        self.assertEqual(transcriber.mlx_repository("small"), "mlx-community/whisper-small-mlx")
        self.assertEqual(transcriber.mlx_repository("some/model"), "some/model")

    def test_fetches_ahead_on_a_gpu_unless_set(self):
        original = dict(transcriber.os.environ)
        try:
            transcriber.os.environ.pop("PREFETCH", None)
            self.assertTrue(transcriber.prefetch_wanted("cuda"))
            self.assertTrue(transcriber.prefetch_wanted("mlx"))
            self.assertFalse(transcriber.prefetch_wanted("cpu"))
            transcriber.os.environ["PREFETCH"] = "on"
            self.assertTrue(transcriber.prefetch_wanted("cpu"))
            transcriber.os.environ["PREFETCH"] = "off"
            self.assertFalse(transcriber.prefetch_wanted("cuda"))
        finally:
            transcriber.os.environ.clear()
            transcriber.os.environ.update(original)

    def test_waits_while_boat_is_busy(self):
        FakeBoat.audio = [(429, b"busy"), (429, b"busy"), (200, b"fLaC")]
        pauses = []

        self.assertEqual(self.boat.audio("j1", sleep=pauses.append), b"fLaC")
        self.assertEqual(pauses, [7, 7])

    def test_stops_when_the_video_is_no_longer_ours(self):
        FakeBoat.audio = [(409, b"no longer yours")]

        with self.assertRaises(transcriber.NotOurs):
            self.boat.audio("j1")

    def test_logs_why_boat_took_a_video_back(self):
        for answer, reason in [(b"the video has no audio track", "the video has no audio track"), (b"", "it is no longer this client's")]:
            FakeBoat.calls = []
            FakeBoat.audio = [(409, answer)]

            with self.assertLogs(transcriber.log, "WARNING") as logs:
                self.assertIsNone(transcriber.work_on(self.boat, {"id": "j1", "relativePath": "a.mkv"}, FakeWhisper()))

            self.assertEqual(logs.output, [f"WARNING:{transcriber.log.name}:a.mkv dropped: {reason}"])
            self.assertEqual([c for c in FakeBoat.calls if c[0].endswith("/fail")], [])

    def test_reports_a_video_boat_cant_read(self):
        FakeBoat.audio = [(422, b"Stream map 0:a:0 matches no streams.")]

        with self.assertRaises(RuntimeError) as raised:
            self.boat.audio("j1")
        self.assertIn("matches no streams", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
