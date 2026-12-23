#!/usr/bin/env python3
"""A transcription client of boat: takes a video without subtitles from boat, transcribes its speech with
faster-whisper and uploads the subtitle, which boat writes next to the video. Runs until stopped, several clients
can work in parallel, each on another video. boat says which spoken languages it wants (SUBTITLE_LANGUAGES, English by
default): the client listens to a few stretches of speech first and skips a video which speaks another one.

Settings (environment):
  BOAT_URL          boat as the client reaches it, e.g. https://boat.example.org (the api is below /boat/api/transcription)
  BOAT_USER         a user with the role TRANSCRIBER (admin page: "Manage users", "Add user", group "Transcription client")
  BOAT_PASSWORD     its password; the client gets the sound of the videos from boat as well
  CLIENT_NAME       tells several clients of one user apart, default: the host name
  WHISPER_MODEL     default large-v3-turbo; small or medium are faster on a cpu
  WHISPER_DEVICE    auto (default), cpu, cuda (NVIDIA, and AMD with the ROCm build of CTranslate2) or mlx (the gpu of
                    an Apple chip, needs requirements-mlx.txt; auto doesn't take it)
  WHISPER_COMPUTE   default: int8 on a cpu, float16 on a gpu (mlx chooses itself)
  WHISPER_THREADS   cpu threads, default: all
  POLL_SECONDS      how long to wait when there is nothing to do, default 60
  IDLE_EXIT_ATTEMPTS  ends the client once boat had no video that many times in a row, default 0: it runs until stopped
  UNREACHABLE_EXIT_SECONDS  with IDLE_EXIT_ATTEMPTS: ends it after that long without reaching boat, default 300
  PREFETCH          auto (default: on with a gpu), on or off: fetch the sound of the next video while transcribing
  GPU_CLIENTS       with several gpus a client works on each, as CLIENT_NAME-gpu0, -gpu1 ...; this many at most (default all)
"""
import base64
import http.client
import io
import json
import logging
import os
import re
import signal
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

API = "/boat/api/transcription"
HEARTBEAT_SECONDS = 60
SAMPLING_RATE = 16000
AUDIO_READ_TIMEOUT_SECONDS = 600
# boat extracts the sound of a few videos at once, a client waits that long at most for its turn
MAX_AUDIO_WAIT_SECONDS = 3 * 3600
# the spoken language is heard in that many stretches of 30 s of speech, spread over the video
LANGUAGE_WINDOWS = 5
WINDOW_SAMPLES = 30 * SAMPLING_RATE
# below that (the mean of the stretches) the language counts as unsure and the video is skipped
MIN_LANGUAGE_PROBABILITY = 0.5
# boat keeps a video for its client 10 minutes without a heartbeat, also over a restart of boat: a client asks again
# that long while boat can't be reached, then gives up on the video
RETRY_SECONDS = 9 * 60
RETRY_PAUSE_SECONDS = 15
# what boat (or a proxy in front of it) answers while it starts or stops
UNAVAILABLE_STATUSES = {502, 503, 504}

log = logging.getLogger("transcriber")


class NotOurs(Exception):
    """boat took the video back: it is another client's (this one was silent too long), was cleared or has no audio track.
    The reason boat gave is the message."""

    def __init__(self, reason=""):
        super().__init__(reason.strip() or "it is no longer this client's")


class BoatUnavailable(Exception):
    """boat can't be reached or broke the connection off, mostly because it restarts: worth asking again."""


# what urllib raises when the connection fails or breaks off (ConnectionError covers refused and reset)
CONNECTION_ERRORS = (urllib.error.URLError, http.client.HTTPException, ConnectionError, TimeoutError, socket.timeout)


def unavailable(what, error):
    return BoatUnavailable(f"{what}: {getattr(error, 'reason', None) or error}")


def with_retries(action, keep_going=lambda: True, sleep=time.sleep, clock=time.monotonic, seconds=RETRY_SECONDS):
    """action() again while boat is unavailable, for [seconds] at most; the last BoatUnavailable is raised then."""
    deadline = None
    while True:
        try:
            return action()
        except BoatUnavailable as error:
            deadline = deadline if deadline is not None else clock() + seconds
            if clock() >= deadline or not keep_going():
                raise
            log.warning("%s, asking again in %s s", error, RETRY_PAUSE_SECONDS)
            sleep(RETRY_PAUSE_SECONDS)


class Boat:
    """The api of boat, see TranscriptionApiController."""

    def __init__(self, url, user, password, client, timeout=60):
        self.url = url.rstrip("/")
        self.client = client
        self.timeout = timeout
        self.authorization = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()

    def _send(self, path, params=None, body=b"", content_type="application/x-www-form-urlencoded", method="POST"):
        query = urllib.parse.urlencode({"client": self.client, **(params or {})})
        request = urllib.request.Request(f"{self.url}{API}{path}?{query}", data=body, method=method)
        request.add_header("Authorization", self.authorization)
        request.add_header("Content-Type", content_type)
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            body = error.read()
            if error.code in UNAVAILABLE_STATUSES:
                # 503 is also boat's answer to a claim while it can't hand out videos, with the reason
                reason = body[:200].decode("utf-8", "replace").strip()
                raise BoatUnavailable(f"{path.rsplit('/', 1)[-1]}: boat answers HTTP {error.code}" + (f" ({reason})" if reason else ""))
            return error.code, body
        except CONNECTION_ERRORS as error:
            raise unavailable(f"{path.rsplit('/', 1)[-1]}: boat can't be reached", error)

    def claim(self):
        """The next video {"id", "relativePath", "languages"}, None if there is nothing to do."""
        status, body = self._send("/claim")
        if status == 204:
            return None
        if status != 200:
            raise RuntimeError(f"claim: HTTP {status} {body[:200]!r}")
        return json.loads(body)

    def waiting(self):
        """How many videos wait to be transcribed, none is taken."""
        status, body = self._send("/queue", body=None, method="GET")
        if status != 200:
            raise RuntimeError(f"queue: HTTP {status} {body[:200]!r}")
        return json.loads(body)["waiting"]

    def audio(self, job_id, keep_going=lambda: True, sleep=time.sleep):
        """The sound of the video as 16 kHz mono FLAC, boat extracts it with ffmpeg as it sends it (minutes for a film).
        Waits for its turn while boat is busy with others. A connection which fails or breaks off raises BoatUnavailable:
        boat restarted, or ffmpeg failed midway (it breaks the connection off then, a short answer would look whole)."""
        query = urllib.parse.urlencode({"client": self.client})
        waited = 0
        while True:
            request = urllib.request.Request(f"{self.url}{API}/{job_id}/audio?{query}")
            request.add_header("Authorization", self.authorization)
            try:
                # the timeout is per read: ffmpeg sends as it reads the video
                with urllib.request.urlopen(request, timeout=AUDIO_READ_TIMEOUT_SECONDS) as response:
                    return response.read()
            except urllib.error.HTTPError as error:
                body = error.read()[:300].decode("utf-8", "replace")
                if error.code == 409:
                    raise NotOurs(body)
                if error.code in UNAVAILABLE_STATUSES:
                    raise BoatUnavailable(f"audio: boat answers HTTP {error.code}")
                if error.code != 429:
                    raise RuntimeError(f"audio: HTTP {error.code} {body}")
                pause = int(error.headers.get("Retry-After") or 60)
                if waited >= MAX_AUDIO_WAIT_SECONDS or not keep_going():
                    raise RuntimeError("audio: boat stayed busy")
                log.info("boat is busy with the sound of other videos, asking again in %s s", pause)
                sleep(pause)
                waited += pause
            except CONNECTION_ERRORS as error:
                raise unavailable("audio: the sound was cut off or boat can't be reached", error)

    def heartbeat(self, job_id):
        status, body = self._send(f"/{job_id}/heartbeat")
        if status == 409:
            raise NotOurs(body[:300].decode("utf-8", "replace"))
        if status != 204:
            raise RuntimeError(f"heartbeat: HTTP {status} {body[:200]!r}")

    def result(self, job_id, srt, language, probability, model=None):
        """The file name boat wrote, None if boat didn't take it (the reason is logged)."""
        params = {"language": language, "probability": f"{probability:.3f}"}
        if model:
            params["model"] = model
        status, body = self._send(f"/{job_id}/result", params, srt.encode("utf-8"), "application/x-subrip")
        if status == 200:
            return json.loads(body)["fileName"]
        if status == 409:
            raise NotOurs(body[:300].decode("utf-8", "replace"))
        log.warning("boat didn't take the subtitle: HTTP %s %s", status, body[:300].decode("utf-8", "replace"))
        return None

    def skip(self, job_id, language, reason=None, probability=0.0, model=None):
        """The video speaks [language], not one boat wants (None: no speech, or not sure which), it isn't transcribed."""
        params = {"language": language or ""}
        if language:
            params["probability"] = f"{probability:.3f}"  # boat only writes a sure language into the video
            if model:
                params["model"] = model
        if reason:
            params["reason"] = reason[:300]
        status, body = self._send(f"/{job_id}/skip", params)
        if status == 409:
            raise NotOurs(body[:300].decode("utf-8", "replace"))
        if status != 204:
            raise RuntimeError(f"skip: HTTP {status} {body[:200]!r}")

    def fail(self, job_id, error):
        self._send(f"/{job_id}/fail", {"error": str(error)[:300]})


def client_name(name):
    """What boat takes as a client name: 1-64 letters, digits or . _ @ -"""
    return re.sub(r"[^A-Za-z0-9._@-]", "-", name)[:64] or "client"


def timestamp(seconds):
    """00:01:02,345"""
    millis = max(0, int(round(seconds * 1000)))
    hours, millis = divmod(millis, 3_600_000)
    minutes, millis = divmod(millis, 60_000)
    secs, millis = divmod(millis, 1000)
    return f"{hours:02d}:{minutes:02d}:{secs:02d},{millis:03d}"


def to_srt(segments):
    """The SRT of (start, end, text) segments, empty texts left out."""
    cues = []
    for start, end, text in segments:
        text = text.strip()
        if text:
            cues.append(f"{len(cues) + 1}\n{timestamp(start)} --> {timestamp(max(end, start))}\n{text}\n")
    return "\n".join(cues)


def decode_audio(flac):
    """The FLAC of boat as 16 kHz mono float32, what faster-whisper takes."""
    import av
    import numpy as np

    chunks = []
    with av.open(io.BytesIO(flac), format="flac") as container:
        for frame in container.decode(audio=0):
            chunks.append(frame.to_ndarray().reshape(-1).astype(np.float32) / float(1 << (8 * frame.format.bytes - 1)))
    if not chunks:
        raise RuntimeError("no audio in the answer of boat")
    return np.concatenate(chunks)


def windows(length, count=LANGUAGE_WINDOWS, size=WINDOW_SAMPLES):
    """(start, end) of [count] stretches of [size] samples spread evenly over [length], fewer when it is short."""
    if length <= size:
        return [(0, length)] if length > 0 else []
    count = min(count, length // size)
    step = (length - size) / max(count - 1, 1)
    return [(int(i * step), int(i * step) + size) for i in range(count)]


def spoken_language(window_probabilities):
    """(language, probability, text) from the language probabilities [(language, probability), ...] of each stretch:
    the language with the highest mean, None when there was nothing to listen to."""
    if not window_probabilities:
        return None, 0.0, "no speech"
    sums = {}
    for probabilities in window_probabilities:
        for language, probability in probabilities:
            sums[language] = sums.get(language, 0.0) + probability
    ranked = sorted(((total / len(window_probabilities), language) for language, total in sums.items()), reverse=True)
    text = ", ".join(f"{language} {probability * 100:.0f} %" for probability, language in ranked[:3])
    return ranked[0][1], ranked[0][0], text


def check_language(language, probability, text, wanted):
    """None if the video is to be transcribed in [language], else (language to report or None, reason) to skip it."""
    if language is None:
        return None, "no speech found"
    if wanted and language not in wanted:
        return language, None
    if probability < MIN_LANGUAGE_PROBABILITY:
        return None, f"not sure which language it speaks ({text})"
    return None


def auto_device(count=None):
    """cuda if CTranslate2 sees a gpu, else cpu, with the reason logged: a gpu it can't use (no driver in the
    container, a notebook without its accelerator turned on, a CUDA it wasn't built for) is easily missed otherwise."""
    try:
        if count is None:
            import ctranslate2
            count = ctranslate2.get_cuda_device_count
        # the ROCm build of CTranslate2 (Dockerfile.rocm) has the AMD gpus as "cuda" too
        if count() > 0:
            return "cuda"
        log.info("CTranslate2 sees no gpu (WHISPER_DEVICE=cuda tells why), using the cpu")
    except Exception as error:
        log.warning("CTranslate2 can't look for a gpu, using the cpu: %s", error)
    return "cpu"


def speech_stretches(audio):
    """A few stretches of the speech of [audio], without the silence and music between it."""
    import numpy as np
    from faster_whisper.vad import VadOptions, collect_chunks, get_speech_timestamps

    chunks, _ = collect_chunks(audio, get_speech_timestamps(audio, VadOptions()))
    speech = np.concatenate(chunks, axis=0) if chunks else audio[:0]
    return [speech[start:end] for start, end in windows(len(speech))]


def speech_groups(chunks, size):
    """The speech [chunks] ({"start", "end"} in samples) in groups of about [size] samples of speech."""
    groups, length = [], 0
    for chunk in chunks:
        if not groups or length >= size:
            groups.append([])
            length = 0
        groups[-1].append(chunk)
        length += chunk["end"] - chunk["start"]
    return groups


def gpu_count():
    """The gpus CTranslate2 sees (CUDA_VISIBLE_DEVICES limits them), 0 if it can't look."""
    try:
        import ctranslate2
        return ctranslate2.get_cuda_device_count()
    except Exception:
        return 0


def gpu_clients(name, device, gpus, setting):
    """(client name, gpu index) of each client to run: one on each gpu, GPU_CLIENTS of them at most (all if not a
    number above 0); with more than one, the name tells boat which gpu works on what."""
    count = gpus if device == "cuda" else 1
    try:
        wanted = int(setting)
        if wanted > 0:
            count = min(count, wanted)
    except (TypeError, ValueError):
        pass
    count = max(count, 1)
    if count == 1:
        return [(name, 0)]
    return [(f"{name}-gpu{index}", index) for index in range(count)]


class Whisper:
    """faster-whisper, the model is loaded once, on gpu [index] for cuda."""

    def __init__(self, device=None, index=0):
        from faster_whisper import WhisperModel

        device = device or os.environ.get("WHISPER_DEVICE", "auto")
        if device == "auto":
            device = auto_device()
        compute = os.environ.get("WHISPER_COMPUTE") or ("float16" if device == "cuda" else "int8")
        model = os.environ.get("WHISPER_MODEL", "large-v3-turbo")
        self.device = device
        self.model_name = model
        where = f"{device} {index}" if device == "cuda" else device
        log.info("loading %s on %s (%s)", model, where, compute)
        self.model = WhisperModel(model, device=device, device_index=index, compute_type=compute,
                                  cpu_threads=int(os.environ.get("WHISPER_THREADS", "0")))

    def detect(self, audio):
        """(language, probability, text) of the speech of [audio], heard in a few stretches spread over it (the start
        alone may be a song or a scene in another language); language None if there is no speech."""
        return spoken_language([self.model.detect_language(audio=stretch)[2] for stretch in speech_stretches(audio)])

    def transcribe(self, audio, language, keep_going):
        """The segments of [audio] spoken in [language], stops early when keep_going() turns false."""
        segments, info = self.model.transcribe(audio, language=language, vad_filter=True, beam_size=5)
        log.info("transcribing in %s, %.0f minutes", language, info.duration / 60)
        done = []
        for segment in segments:
            if not keep_going():
                raise NotOurs()
            done.append((segment.start, segment.end, segment.text))
        return done

    def try_out(self, audio):
        """Runs the model on [audio] whether it has speech or not, raises (or crashes) if it can't."""
        self.model.detect_language(audio=audio)
        segments, _ = self.model.transcribe(audio, language="en", beam_size=5, temperature=0)
        list(segments)


# the repositories of mlx-community aren't named alike
MLX_MODELS = {"large-v3-turbo": "mlx-community/whisper-large-v3-turbo", "turbo": "mlx-community/whisper-large-v3-turbo"}
# mlx-whisper transcribes in one go: after that much speech it is asked whether the video is still ours
MLX_GROUP_SAMPLES = 300 * SAMPLING_RATE


def mlx_repository(model):
    """The Hugging Face repository of a whisper [model] for MLX; one with a / is taken as it is."""
    return model if "/" in model else MLX_MODELS.get(model, f"mlx-community/whisper-{model}-mlx")


class MlxWhisper:
    """mlx-whisper, on the gpu of an Apple chip, which CTranslate2 can't use. Without beam search, and the speech is
    found by the voice detection of faster-whisper: mlx-whisper has none and makes up text for music and silence."""

    def __init__(self):
        from concurrent.futures import ThreadPoolExecutor

        model = os.environ.get("WHISPER_MODEL", "large-v3-turbo")
        self.device = "mlx"
        self.model_name = model
        self.repository = mlx_repository(model)
        # MLX works in the thread it was started in only: the model is loaded and used in this one
        self.thread = ThreadPoolExecutor(1, "mlx")
        log.info("loading %s on mlx (%s)", model, self.repository)
        self.thread.submit(self._load).result()

    def _load(self):
        import mlx.core as mx
        from mlx_whisper.transcribe import ModelHolder

        # half precision is for the gpu, on a cpu it is many times slower
        self.half = mx.metal.is_available()
        # the one mlx_whisper.transcribe takes, it loads it only once
        return ModelHolder.get_model(self.repository, mx.float16 if self.half else mx.float32)

    def _language(self, audio):
        import mlx.core as mx
        from mlx_whisper.audio import N_FRAMES, N_SAMPLES, log_mel_spectrogram, pad_or_trim

        model = self._load()
        mel = log_mel_spectrogram(audio, n_mels=model.dims.n_mels, padding=N_SAMPLES)
        _, probabilities = model.detect_language(pad_or_trim(mel, N_FRAMES, axis=-2).astype(mx.float16 if self.half else mx.float32))
        return list(probabilities.items())

    def _segments(self, audio, language, **options):
        import mlx_whisper

        # condition_on_previous_text: without beam search it is prone to repeat a line over and over with it
        return mlx_whisper.transcribe(audio, path_or_hf_repo=self.repository, language=language,
                                      condition_on_previous_text=False, fp16=self.half, **options)["segments"]

    def detect(self, audio):
        """As Whisper.detect."""
        return spoken_language([self.thread.submit(self._language, stretch).result() for stretch in speech_stretches(audio)])

    def transcribe(self, audio, language, keep_going):
        """As Whisper.transcribe."""
        import numpy as np
        from faster_whisper.vad import SpeechTimestampsMap, VadOptions, get_speech_timestamps

        log.info("transcribing in %s, %.0f minutes", language, len(audio) / SAMPLING_RATE / 60)
        done = []
        for chunks in speech_groups(get_speech_timestamps(audio, VadOptions()), MLX_GROUP_SAMPLES):
            if not keep_going():
                raise NotOurs()
            speech = np.concatenate([audio[chunk["start"]:chunk["end"]] for chunk in chunks])
            # from the time in the speech to the time in the video
            times = SpeechTimestampsMap(chunks, SAMPLING_RATE)
            for segment in self.thread.submit(self._segments, speech, language).result():
                done.append((times.get_original_time(segment["start"]),
                             times.get_original_time(segment["end"], is_end=True), segment["text"]))
        return done

    def try_out(self, audio):
        """As Whisper.try_out, and raises without a gpu: MLX is slower than CTranslate2 on a cpu."""
        if not self.half:
            raise RuntimeError("MLX has no gpu here")
        self.thread.submit(self._language, audio).result()
        self.thread.submit(self._segments, audio, "en", temperature=0.0).result()


def load_whisper(device=None, index=0):
    """The engine for [device] (default WHISPER_DEVICE)."""
    if (device or os.environ.get("WHISPER_DEVICE")) == "mlx":
        return MlxWhisper()
    return Whisper(device, index)


class Heartbeat:
    """Tells boat every minute that the video is still worked on; lost once boat gave it to another client."""

    def __init__(self, boat, job_id):
        self.stop = threading.Event()
        self.lost = threading.Event()
        self.thread = threading.Thread(target=self._beat, args=(boat, job_id), daemon=True)
        self.thread.start()

    def _beat(self, boat, job_id):
        while not self.stop.wait(HEARTBEAT_SECONDS):
            try:
                boat.heartbeat(job_id)
            except NotOurs:
                self.lost.set()
                return
            except Exception as error:
                # boat may restart, the video stays ours for 10 minutes
                log.warning("heartbeat failed: %s", error)

    def ours(self):
        return not self.lost.is_set()

    def close(self):
        self.stop.set()


class Prepared:
    """A video taken from boat with its heartbeat going, and its sound once fetched (or why that failed)."""

    def __init__(self, boat, job, keep_going=lambda: True):
        self.boat, self.job = boat, job
        heart = self.heart = Heartbeat(boat, job["id"])
        # without self: in a reference cycle the sound (hundreds of MB) would wait for the garbage collector, which
        # doesn't see its size and rarely runs, so that the sounds of many videos pile up
        self.keep_going = lambda: heart.ours() and keep_going()
        self._audio = None
        self._error = None

    def fetch(self, decode=decode_audio, sleep=time.sleep, clock=time.monotonic):
        try:
            flac = with_retries(lambda: self.boat.audio(self.job["id"], self.keep_going, sleep), self.keep_going, sleep, clock)
            self._audio = decode(flac)
        except Exception as error:
            self._error = error
        return self

    def audio(self, decode=decode_audio, sleep=time.sleep, clock=time.monotonic):
        if self._audio is None and self._error is None:
            self.fetch(decode, sleep, clock)
        if self._error is not None:
            raise self._error
        return self._audio

    def close(self):
        """Stops the heartbeat and lets go of the sound, and of the error: its traceback leads back to this video."""
        self.heart.close()
        self._audio = None
        self._error = None


def work_on(boat, job, whisper, decode=decode_audio, sleep=time.sleep, clock=time.monotonic, prepared=None,
            audio_ready=lambda: None):
    """Transcribes one video in a language boat wants, with a heartbeat to boat while it works. The file name written,
    or None (skipped, failed or no longer ours). [prepared] is the video with its sound fetched already, audio_ready()
    is called once the sound is there (the next video's can be fetched while this one is transcribed)."""
    prepared = prepared or Prepared(boat, job)
    heart = prepared.heart
    started = time.monotonic()
    try:
        log.info("transcribing %s", job["relativePath"])
        def retried(action):
            return with_retries(action, heart.ours, sleep, clock)

        audio = prepared.audio(decode, sleep, clock)
        audio_ready()
        language, probability, heard = whisper.detect(audio)
        log.info("spoken: %s", heard)
        model = getattr(whisper, "model_name", None)
        skip = check_language(language, probability, heard, job.get("languages") or [])
        if skip is not None:
            reported, reason = skip
            log.info("%s skipped: %s", job["relativePath"], reason or f"speaks {language}, wanted {', '.join(job['languages'])}")
            retried(lambda: boat.skip(job["id"], reported, reason, probability, model))
            return None
        segments = whisper.transcribe(audio, language, heart.ours)
        if not heart.ours():
            raise NotOurs()
        srt = to_srt(segments)
        # the transcript is kept while boat restarts
        file_name = retried(lambda: boat.result(job["id"], srt, language, probability, model))
        log.info("%s written in %.0f minutes", file_name, (time.monotonic() - started) / 60)
        return file_name
    except NotOurs as error:
        log.warning("%s dropped: %s", job["relativePath"], error)
        return None
    except BoatUnavailable as error:
        log.warning("gave up on %s: %s", job["relativePath"], error)
        report_failure(boat, job, str(error))
        return None
    except Exception as error:
        log.exception("transcription of %s failed", job["relativePath"])
        report_failure(boat, job, f"{type(error).__name__}: {error}")
        return None
    finally:
        prepared.close()


def report_failure(boat, job, error):
    """Tells boat the video failed; if boat can't be reached, it gives the video to the next client by itself."""
    try:
        boat.fail(job["id"], error)
    except (BoatUnavailable, NotOurs) as unreachable:
        log.warning("couldn't tell boat that %s failed: %s", job["relativePath"], unreachable)


class Upcoming:
    """Takes the next video from boat and fetches its sound in the background, while the current one is transcribed."""

    def __init__(self, boat, running, decode):
        self.prepared = None
        self.thread = threading.Thread(target=self._take, args=(boat, running, decode), daemon=True)
        self.thread.start()

    def _take(self, boat, running, decode):
        try:
            job = boat.claim()
        except Exception as error:
            log.warning("no next video from boat: %s", error)
            return
        if job is None:
            return
        log.info("fetching the sound of %s meanwhile", job["relativePath"])
        self.prepared = Prepared(boat, job, running).fetch(decode)

    def take(self):
        """The next video with its sound (or its error), None if boat had none."""
        self.thread.join()
        return self.prepared


def run(boat, whisper, poll_seconds, running, decode=decode_audio, prefetch=False, idle_attempts=0,
        unreachable_seconds=300, clock=time.monotonic):
    """Works on one video after the other; with [prefetch] the sound of the next one is fetched while one is
    transcribed, so that a gpu doesn't wait for boat to read a video. With [idle_attempts] it ends once boat had no video
    that many times in a row, or couldn't be reached for [unreachable_seconds]."""
    upcoming = None
    empty = 0
    unreachable_since = None
    while running():
        prepared = upcoming.take() if upcoming is not None else None
        upcoming = None
        if prepared is not None:
            job = prepared.job
        else:
            unreachable = False
            try:
                job = boat.claim()
            except Exception as error:
                # restarting, or not configured (503 with the reason): asked again after the pause
                log.warning("no video from boat: %s", error)
                job = None
                unreachable = isinstance(error, BoatUnavailable)
            if job is None:
                if unreachable:
                    empty = 0
                    unreachable_since = unreachable_since if unreachable_since is not None else clock()
                    if idle_attempts and clock() - unreachable_since >= unreachable_seconds:
                        log.info("boat can't be reached for %.0f minutes, ending", unreachable_seconds / 60)
                        return
                else:
                    empty += 1
                    unreachable_since = None
                    if idle_attempts and empty >= idle_attempts:
                        log.info("no video %d times in a row, ending", empty)
                        return
                for _ in range(poll_seconds):
                    if not running():
                        return
                    time.sleep(1)
                continue

        empty = 0
        unreachable_since = None

        def audio_ready():
            nonlocal upcoming
            if prefetch and running():
                upcoming = Upcoming(boat, running, decode)

        try:
            work_on(boat, job, whisper, decode, prepared=prepared, audio_ready=audio_ready)
        except Exception:
            # a client which stops would wait for Docker to start it again, the video goes on after the lease
            log.exception("working on %s went wrong", job.get("relativePath"))
    if upcoming is not None:
        left = upcoming.take()
        if left is not None:
            # boat gives it to the next client after the lease
            left.close()
            log.info("stopped, %s is left to another client", left.job["relativePath"])


def prefetch_wanted(device):
    """PREFETCH: on, off or auto (default), which fetches ahead on a gpu: there a video is transcribed in about the time
    boat takes to read it, a cpu is so much slower that the wait for the sound hardly counts."""
    value = os.environ.get("PREFETCH", "auto").strip().lower()
    if value in ("1", "true", "on", "yes"):
        return True
    if value in ("0", "false", "off", "no"):
        return False
    return device in ("cuda", "mlx")


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    device = os.environ.get("WHISPER_DEVICE", "auto")
    if device == "auto":
        device = auto_device()
    name = client_name(os.environ.get("CLIENT_NAME") or socket.gethostname())
    clients = gpu_clients(name, device, gpu_count() if device == "cuda" else 0, os.environ.get("GPU_CLIENTS"))
    if len(clients) > 1:
        # which gpu a line is of
        for handler in logging.getLogger().handlers:
            handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s [%(threadName)s] %(message)s"))
        log.info("%d gpus, a client on each: %s", len(clients), ", ".join(client for client, _ in clients))
    # the models one after the other: the first downloads it, the others find it
    workers = [(Boat(os.environ["BOAT_URL"], os.environ["BOAT_USER"], os.environ["BOAT_PASSWORD"], client),
                load_whisper(device, index), index) for client, index in clients]
    stopping = threading.Event()
    # stops after the video being worked on, if it is given the time (docker stop -t); else boat gives the video to the next client
    signal.signal(signal.SIGTERM, lambda *_: stopping.set())
    signal.signal(signal.SIGINT, lambda *_: stopping.set())
    prefetch = prefetch_wanted(device)
    log.info("fetching the sound of the next video while transcribing: %s", "on" if prefetch else "off")
    poll_seconds = int(os.environ.get("POLL_SECONDS", "60"))
    idle_attempts = int(os.environ.get("IDLE_EXIT_ATTEMPTS", "0"))
    unreachable_seconds = int(os.environ.get("UNREACHABLE_EXIT_SECONDS", "300"))
    threads = [threading.Thread(target=run, name=f"gpu{index}" if len(workers) > 1 else "client",
                                args=(boat, whisper, poll_seconds, lambda: not stopping.is_set()),
                                kwargs={"prefetch": prefetch, "idle_attempts": idle_attempts,
                                        "unreachable_seconds": unreachable_seconds})
               for boat, whisper, index in workers]
    for thread in threads:
        thread.start()
    # joined with a timeout, so that the main thread still takes the signals
    while any(thread.is_alive() for thread in threads):
        for thread in threads:
            thread.join(1)


if __name__ == "__main__":
    main()
