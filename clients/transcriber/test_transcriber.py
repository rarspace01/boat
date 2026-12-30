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

    def __init__(self, heard=(("en", 0.97),), segments=None, error=None):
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

    def test_adds_a_random_part_to_the_name(self):
        self.assertRegex(transcriber.unique_name("my pc"), r"^my-pc-[0-9a-f]{6}$")
        self.assertNotEqual(transcriber.unique_name("my-pc"), transcriber.unique_name("my-pc"))
        name, _ = transcriber.gpu_clients(transcriber.unique_name("x" * 80, "3fa91c"), "cuda", 12, None)[11]
        self.assertTrue(name.endswith("-3fa91c-gpu11"), name)
        self.assertLessEqual(len(name), 64)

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
        whisper = FakeWhisper(heard=[("ja", 0.95), ("en", 0.02)])

        self.assertIsNone(transcriber.work_on(self.boat, {"id": "j3", "relativePath": "x.mkv", "languages": ["en", "de"]}, whisper, lambda flac: "audio"))

        self.assertEqual(whisper.transcribed, [])
        skip = [c for c in FakeBoat.calls if c[0].endswith("/skip")][0]
        self.assertEqual(skip[0], "/boat/api/transcription/j3/skip")
        self.assertEqual(skip[1], {"client": "pc", "language": "ja", "probability": "0.950", "model": "small"})
        self.assertEqual([c for c in FakeBoat.calls if c[0].endswith("/result")], [])

    def test_skips_a_video_without_speech_or_of_an_unsure_language(self):
        for heard, reason in [([], "no speech found"),
                              ([("ja", 0.4), ("en", 0.2)], "not sure which language it speaks (ja 40 %, en 20 %)")]:
            FakeBoat.calls = []
            whisper = FakeWhisper(heard=heard)

            transcriber.work_on(self.boat, {"id": "j4", "relativePath": "x.mkv", "languages": ["en"]}, whisper, lambda flac: "audio")

            self.assertEqual(whisper.transcribed, [])
            skip = [c for c in FakeBoat.calls if c[0].endswith("/skip")][0]
            self.assertEqual(skip[1], {"client": "pc", "reason": reason})

    def test_transcribes_any_language_for_a_boat_which_names_none(self):
        whisper = FakeWhisper(heard=[("ja", 0.95)])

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
        heard = transcriber.spoken_languages(
            [[("en", 0.9), ("ja", 0.1)], [("ja", 0.95), ("en", 0.05)], [("ja", 0.9), ("zh", 0.1)]])
        self.assertEqual(heard[0][0], "ja")
        self.assertAlmostEqual(heard[0][1], 0.65)
        self.assertEqual(transcriber.heard_text(heard), "ja 65 %, en 32 %, zh 3 %")
        self.assertEqual(transcriber.spoken_languages([]), [])
        self.assertEqual(transcriber.heard_text([]), "no speech")

    def test_only_skips_a_video_when_another_language_is_sure(self):
        choose = transcriber.choose_language
        self.assertEqual(choose([("ja", 0.97), ("en", 0.01)], ["ja"]), ("ja", 0.97, None))
        # taken for Korean, but Japanese was heard too
        self.assertEqual(choose([("ko", 0.59), ("ja", 0.36), ("en", 0.03)], ["ja"]), ("ja", 0.36, None))
        self.assertEqual(choose([("ja", 0.499), ("en", 0.38)], ["ja"]), ("ja", 0.499, None))
        self.assertEqual(choose([("ko", 0.6), ("en", 0.3)], ["ja"])[0], "ko")
        self.assertEqual(choose([("ko", 0.6), ("en", 0.3)], ["ja"])[2], "speaks ko, wanted ja")
        self.assertIsNotNone(choose([("ko", 0.8), ("ja", 0.2)], ["ja"])[2])
        self.assertIsNone(choose([("ko", 0.4), ("ja", 0.2)], ["ja"])[0])
        self.assertIsNotNone(choose([("ko", 0.4), ("ja", 0.2)], ["ja"])[2])
        self.assertEqual(choose([("ko", 0.5), ("de", 0.3), ("ja", 0.2)], ["ja", "de"]), ("de", 0.3, None))
        self.assertIsNotNone(choose([("ko", 0.45), ("ja", 0.4)], [])[2])

    def test_cuts_the_speech_into_stretches_between_its_parts(self):
        chunks = [{"start": 100, "end": 140}, {"start": 200, "end": 250}, {"start": 300, "end": 320}, {"start": 500, "end": 600}]
        self.assertEqual(transcriber.speech_windows(chunks, 100), [(0, 90), (90, 110), (110, 210)])
        self.assertEqual(transcriber.speech_windows([], 100), [])

    def test_cuts_the_speech_at_a_long_pause_if_there_is_one_late_enough(self):
        def cuts(*lengths_and_pauses):
            chunks, position = [], 0
            for length, pause in lengths_and_pauses:
                chunks.append({"start": position, "end": position + length})
                position += length + pause
            return [end for _, end in transcriber.speech_windows(chunks, 90)]

        # the pause after 70 instead of the short one after 85
        self.assertEqual(cuts((40, 0), (30, 5), (15, 0), (20, 0)), [70, 105])
        # too early: the stretch would be short
        self.assertEqual(cuts((40, 5), (30, 0), (15, 0), (20, 0)), [85, 105])
        # the later one of two, and none needed when all of it fits
        self.assertEqual(cuts((60, 5), (10, 5), (15, 0), (20, 0)), [70, 105])
        self.assertEqual(cuts((60, 5), (10, 5), (15, 0)), [85])

    def test_does_a_stretch_again_which_came_out_badly(self):
        def segment(start, end, text="Where is the forest?", avg_logprob=-0.3):
            return mock.Mock(start=start, end=end, text=text, avg_logprob=avg_logprob)

        unheard = transcriber.unheard
        self.assertEqual(unheard([segment(0, 5), segment(6, 29)], 0, 30), [])
        # skipped at the start, in the middle and at the end
        self.assertEqual(unheard([segment(3, 10), segment(15, 20)], 0, 30), [(0, 3), (10, 15), (20, 30)])
        self.assertEqual(unheard([segment(0, 20), segment(5, 6), segment(21, 40)], 0, 30), [])
        self.assertEqual(unheard([segment(100, 130, "no " * 60)], 100, 130), [(100, 130)])
        self.assertEqual(unheard([segment(100, 130, avg_logprob=-1.2)], 100, 130), [(100, 130)])
        self.assertEqual(unheard([], 100, 130), [(100, 130)])

    def test_keeps_the_short_pauses_between_the_speech(self):
        chunks = [{"start": 0, "end": 40}, {"start": 50, "end": 60}, {"start": 60, "end": 70}, {"start": 100, "end": 130}]
        kept = transcriber.keep_short_pauses(chunks, 10)
        self.assertEqual([(chunk["start"], chunk["end"]) for chunk in kept], [(0, 40), (40, 60), (60, 70), (100, 130)])
        self.assertEqual(chunks[1]["start"], 50)
        # cut at the pause of 10, not after 60 where there is none
        self.assertEqual(transcriber.speech_windows(kept, 60)[0], (0, 40))

    def test_transcribes_several_stretches_at_once_on_a_gpu_unless_set(self):
        self.assertEqual(transcriber.batch_size("cuda", None), transcriber.DEFAULT_GPU_BATCH)
        self.assertEqual(transcriber.batch_size("cpu", ""), 1)
        self.assertEqual(transcriber.batch_size("cpu", "4"), 4)
        self.assertEqual(transcriber.batch_size("cuda", "0"), 1)

    def test_transcribes_as_many_stretches_at_once_as_fit_into_the_gpu(self):
        def batch(gigabytes, setting="auto"):
            return transcriber.batch_size("cuda", setting, lambda: int(gigabytes * 1e9))

        self.assertEqual([batch(0.3), batch(1.4), batch(2.2), batch(6), batch(13), batch(80)], [1, 1, 2, 10, 16, 16])
        self.assertEqual(batch(2.2, "12"), 12)

    def test_asks_the_driver_for_the_free_memory(self):
        def told(free, _):
            free._obj.value = 6_000_000_000
            return 0

        cuda = mock.Mock(**{f"{name}.return_value": 0 for name in (
            "cuInit", "cuDeviceGet", "cuDevicePrimaryCtxRetain", "cuCtxPushCurrent_v2")}, **{"cuMemGetInfo_v2.side_effect": told})
        self.assertEqual(transcriber.free_gpu_memory(1, lambda name: cuda), 6_000_000_000)
        self.assertEqual(cuda.cuDeviceGet.call_args.args[1], 1)
        cuda.cuDevicePrimaryCtxRelease_v2.assert_called_once()

        amd = mock.Mock(**{"hipSetDevice.return_value": 0, "hipMemGetInfo.side_effect": told})
        self.assertEqual(transcriber.free_gpu_memory(0, mock.Mock(side_effect=[OSError("no libcuda"), amd])), 6_000_000_000)

        cuda.cuInit.return_value = 100
        self.assertIsNone(transcriber.free_gpu_memory(0, mock.Mock(side_effect=[cuda, OSError("no HIP"), OSError("no HIP")])))

    def whisper(self, batch):
        """A Whisper without its model."""
        whisper = transcriber.Whisper.__new__(transcriber.Whisper)
        whisper.batch = batch
        whisper.compare = 0
        return whisper

    def test_compares_the_text_of_two_transcriptions(self):
        batch = [(1.0, 3.0, "Where is the forest?"), (400.0, 402.0, "Over there.")]
        self.assertEqual(transcriber.alike(batch, [(1.5, 3.0, "where is the forest"), (400.0, 402.0, "Over there!")]), 1.0)
        # the same words at another time aren't the same
        self.assertEqual(transcriber.alike([(1.0, 2.0, "Yes.")], [(700.0, 701.0, "Yes.")]), 0.0)
        self.assertEqual(transcriber.alike([], []), 1.0)
        self.assertEqual(transcriber.most_different(batch, batch), [])
        self.assertEqual(transcriber.most_different(batch + [(70.0, 71.0, "Yes.")], [(1.0, 9.0, "Where is"), (400.0, 402.0, "Over there.")]),
                         [(0, "whereistheforest", "whereis"), (60, "yes", "")])
        self.assertEqual(transcriber.without_counterpart([(2.0, 4.0, "a"), (10.0, 12.0, "b"), (20.0, 21.0, " ")], batch), [(10.0, 12.0, "b")])

    def test_logs_how_the_batch_differs_for_the_first_videos(self):
        whisper = self.whisper(8)
        whisper.compare = 1
        batch, plain = [(1.0, 2.0, "One.")], [(1.0, 2.0, "One."), (65.0, 66.0, "Two.")]
        whisper._at_once = lambda speech, *args: batch if len(speech) == 16000 else batch + [(90.0, 91.0, "Three.")]
        whisper._one_by_one = lambda *args: plain

        def sound(seconds):
            return mock.Mock(chunks=[{"start": 0, "end": 16000}], audio=bytes(16000), speech=lambda: bytes(seconds * 16000))

        whisper.prepare = lambda audio, threshold: sound(3)
        with mock.patch.object(transcriber, "in_video", lambda chunks, segments: segments), \
                mock.patch.object(transcriber, "find_speech", lambda audio: sound(2)):
            with self.assertLogs(transcriber.log, "INFO") as logs:
                self.assertEqual(whisper.transcribe(sound(1), "en", lambda: True), batch)
            text = "\n".join(logs.output)
            self.assertIn("67 % of the text alike, 1 lines only one by one, 0 only in the batch", text)
            self.assertIn("only one by one, no speech for the voice detection 00:01:05 Two.", text)
            self.assertIn("minute from 00:01:00, one by one: two", text)
            self.assertIn("finds 3 s of speech instead of 1 s, 1 more lines", text)
            self.assertIn("only when more sensitive 00:01:30 Three.", text)
            with self.assertLogs(transcriber.log, "INFO") as logs:
                whisper.transcribe(sound(1), "en", lambda: True)
            self.assertNotIn("compared", "\n".join(logs.output))

    def test_keeps_the_subtitle_when_the_comparison_fails(self):
        whisper = self.whisper(8)
        whisper.compare = 1
        whisper._at_once = lambda *args: ["done"]
        whisper._compare = mock.Mock(side_effect=RuntimeError("CUDA"))
        sound = mock.Mock(chunks=[], audio="audio", speech=lambda: "speech")
        with mock.patch.object(transcriber, "in_video", lambda chunks, segments: segments), self.assertLogs(transcriber.log, "ERROR"):
            self.assertEqual(whisper.transcribe(sound, "en", lambda: True), ["done"])
        whisper.compare = 1
        whisper._compare = mock.Mock(side_effect=transcriber.NotOurs())
        with mock.patch.object(transcriber, "in_video", lambda chunks, segments: segments):
            self.assertRaises(transcriber.NotOurs, whisper.transcribe, sound, "en", lambda: True)

    def test_transcribes_less_at_once_when_the_gpu_has_too_little_memory(self):
        whisper, batches = self.whisper(8), []

        def at_once(*args):
            batches.append(whisper.batch)
            if whisper.batch > 2:
                raise RuntimeError("CUDA failed with error out of memory")
            return ["done"]

        whisper._at_once = at_once
        sound = mock.Mock(chunks=[], audio="audio", speech=lambda: "speech")
        with mock.patch.object(transcriber, "in_video", lambda chunks, segments: segments):
            self.assertEqual(whisper.transcribe(sound, "en", lambda: True), ["done"])
            self.assertEqual(whisper.transcribe(sound, "en", lambda: True), ["done"])
        self.assertEqual(batches, [8, 4, 2, 2])

    def test_puts_the_stretches_transcribed_at_once_together(self):
        rate = transcriber.SAMPLING_RATE
        found = [mock.Mock(seek=0, start=0.0, end=9.5, text="One.", avg_logprob=-0.2),
                 # stops early, the rest of the stretch is done again
                 mock.Mock(seek=1000, start=10.0, end=14.0, text="Two.", avg_logprob=-0.2),
                 # ends after its stretch, which is padded with silence, and one which starts there
                 mock.Mock(seek=2000, start=20.0, end=27.0, text="Three.", avg_logprob=-0.2),
                 mock.Mock(seek=2000, start=27.0, end=29.0, text="Thanks.", avg_logprob=-0.2)]
        pipeline = mock.Mock()
        pipeline.return_value.transcribe.return_value = (iter(found), None)
        whisper, again = self.whisper(4), []
        whisper.model = None

        def one_by_one(part, language, keep_going, **options):
            again.append(len(part) / rate)
            return [(1.0, 2.0, "Rest.")]

        whisper._one_by_one = one_by_one
        stretches = [(0, 10 * rate), (10 * rate, 20 * rate), (20 * rate, 25 * rate)]
        with mock.patch.dict("sys.modules", faster_whisper=mock.Mock(BatchedInferencePipeline=pipeline)):
            done = whisper._at_once(bytes(25 * rate), stretches, "en", lambda: True)
        self.assertEqual(done, [(0.0, 9.5, "One."), (10.0, 14.0, "Two."), (15.0, 16.0, "Rest."), (20.0, 25.0, "Three.")])
        self.assertEqual(again, [6.0])
        self.assertEqual(pipeline.return_value.transcribe.call_args.kwargs["batch_size"], 4)

    def test_finds_the_speech_of_the_next_video_while_transcribing(self):
        FakeBoat.jobs = [{"id": "j1", "relativePath": "a.mkv", "languages": ["en"]},
                         {"id": "j2", "relativePath": "b.mkv", "languages": ["en"]}]
        whisper, prepared = FakeWhisper(), []
        second = threading.Event()

        def prepare(audio):
            prepared.append(audio)
            if len(prepared) == 2:
                second.set()
            return f"sound {len(prepared)}"

        transcribe = whisper.transcribe

        def slow(sound, language, keep_going):
            self.assertTrue(second.wait(5))
            return transcribe(sound, language, keep_going)

        whisper.prepare, whisper.transcribe = prepare, slow
        with mock.patch.object(transcriber, "decode_audio", lambda flac: "audio"):
            transcriber.run(self.boat, whisper, 0, lambda: len(whisper.transcribed) < 2, prefetch=True)
        self.assertEqual(whisper.transcribed, [("sound 1", "en"), ("sound 2", "en")])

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

    def test_logs_how_busy_the_gpus_and_the_cpu_were(self):
        lines = ["0, 0, 3800", "1, 100, 3000", "0, 100, 4000", "1, [N/A], 0", "1, 100, 3000", "0, 50, 1"]
        times = iter([0, 1, 2, 3, 60, 60, 61])
        ticks = iter([(100, 1000), (150, 1200)])
        with self.assertLogs(transcriber.log, "INFO") as logs, mock.patch.object(transcriber.os, "cpu_count", lambda: 4):
            transcriber.log_gpu_use(lines, 60, lambda: next(times), lambda: next(ticks))
        self.assertEqual([line.split(":", 2)[2] for line in logs.output], [
            "gpu 0 busy 50 % on average, idle (below 10 %) 50 % of the time, full (from 90 %) 50 %, 4.2 GB used, cpu 25 % of 4 cores",
            "gpu 1 busy 100 % on average, idle (below 10 %) 0 % of the time, full (from 90 %) 100 %, 3.1 GB used, cpu 25 % of 4 cores"])
        self.assertEqual(transcriber.cpu_text(None, (1, 2)), "")

    def test_lists_the_gpus_and_goes_on_without_nvidia_smi(self):
        with self.assertLogs(transcriber.log, "INFO") as logs:
            transcriber.log_gpus(lambda *args, **options: mock.Mock(stdout="GPU 0: Tesla T4\nGPU 1: Tesla T4\n"))
        self.assertEqual(len(logs.output), 2)
        self.assertIn("GPU 1: Tesla T4", logs.output[1])
        missing = mock.Mock(side_effect=FileNotFoundError("nvidia-smi"))
        with self.assertNoLogs(transcriber.log, "INFO"):
            transcriber.log_gpus(missing)
            transcriber.watch_gpus(60, missing)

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
                self.assertIsNone(transcriber.work_on(self.boat, {"id": "j1", "relativePath": "a.mkv"}, FakeWhisper(), lambda flac: "audio"))

            self.assertEqual(logs.output, [f"WARNING:{transcriber.log.name}:a.mkv dropped: {reason}"])
            self.assertEqual([c for c in FakeBoat.calls if c[0].endswith("/fail")], [])

    def test_reports_a_video_boat_cant_read(self):
        FakeBoat.audio = [(422, b"Stream map 0:a:0 matches no streams.")]

        with self.assertRaises(RuntimeError) as raised:
            self.boat.audio("j1")
        self.assertIn("matches no streams", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
