#!/usr/bin/env python3
"""A transcription client of boat: takes a video without subtitles from boat, transcribes its speech with
faster-whisper and uploads the subtitle, which boat writes next to the video. Runs until stopped, several clients
can work in parallel, each on another video. boat says which spoken languages it wants (SUBTITLE_LANGUAGES, English by
default): the client listens to a few stretches of speech first and skips a video which speaks another one.

Settings (environment):
  BOAT_URL          boat as the client reaches it, e.g. https://boat.example.org (the api is below /boat/api/transcription)
  BOAT_USER         a user with the role TRANSCRIBER (admin page: "Manage users", "Add user", group "Transcription client")
  BOAT_PASSWORD     its password; the client gets the sound of the videos from boat as well
  CLIENT_NAME       tells several clients of one user apart, default: the host name; a random part is added at each start
  WHISPER_MODEL     default large-v3-turbo; small or medium are faster on a cpu
  WHISPER_DEVICE    auto (default), cpu, cuda (NVIDIA, and AMD with the ROCm build of CTranslate2) or mlx (the gpu of
                    an Apple chip, needs requirements-mlx.txt; auto doesn't take it)
  WHISPER_COMPUTE   default: int8 on a cpu, float16 on a gpu (mlx chooses itself)
  WHISPER_THREADS   cpu threads, default: all
  WHISPER_BATCH     how many stretches of up to 30 s of speech are transcribed at once, default auto: with cuda
                    as many as fit into the free gpu memory (16 at most), 1 on a cpu (one after the other, each knows
                    the text before it); not for mlx
  WHISPER_COMPARE   for that many videos after the start the log tells how the batch differs from one after the other, and
                    what a more sensitive voice detection finds (takes several times as long), default 0
  POLL_SECONDS      how long to wait when there is nothing to do, default 60
  IDLE_EXIT_ATTEMPTS  ends the client once boat had no video that many times in a row, default 0: it runs until stopped
  UNREACHABLE_EXIT_SECONDS  with IDLE_EXIT_ATTEMPTS: ends it after that long without reaching boat, default 300
  PREFETCH          auto (default: on with a gpu), on or off: fetch the sound of the next video while transcribing
  GPU_LOG_SECONDS   how often the log tells how busy the NVIDIA gpus and the cpu were, default 60, 0: never
  GPU_CLIENTS       with several gpus a client works on each, as CLIENT_NAME-3fa91c-gpu0, -gpu1 ...; this many at most (default all)
"""
import atexit
import base64
import bisect
import ctypes
import difflib
import http.client
import io
import json
import logging
import os
import re
import secrets
import signal
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib

API = "/boat/api/transcription"
HEARTBEAT_SECONDS = 60
SAMPLING_RATE = 16000
AUDIO_READ_TIMEOUT_SECONDS = 600
# boat extracts the sound of a few videos at once, a client waits that long at most for its turn
MAX_AUDIO_WAIT_SECONDS = 3 * 3600
# the spoken language is heard in that many stretches of 30 s of speech, spread over the video
LANGUAGE_WINDOWS = 5
WINDOW_SAMPLES = 30 * SAMPLING_RATE
# what whisper listens to at once
MAX_WINDOW_SAMPLES = 30 * SAMPLING_RATE
# how many stretches at once with cuda: as many as fit into the memory left once the model is loaded, estimated with room
# to spare for large-v3 with float16; halved if it still isn't enough. Beyond the maximum it hardly gets faster
GPU_BYTES_PER_STRETCH = 500_000_000
RESERVED_GPU_BYTES = 1_000_000_000
MAX_GPU_BATCH = 16
# if the driver doesn't tell its free memory
DEFAULT_GPU_BATCH = 8
# transcribed at once, a stretch isn't checked by faster-whisper: the limits it uses itself one after the other
MAX_COMPRESSION_RATIO = 2.4
MIN_LOG_PROBABILITY = -1.0
# so much speech without text in a stretch: whisper skipped it, it is transcribed again
MAX_UNHEARD_SECONDS = 2.0
# faster-whisper leaves pauses from 2 s on out; 0.4 s on both sides belong to the speech already
KEPT_PAUSE_SAMPLES = int(1.2 * SAMPLING_RATE)
# WHISPER_COMPARE: the threshold of the more sensitive voice detection (faster-whisper takes 0.5), and how many lines of
# each difference are logged
SENSITIVE_VAD_THRESHOLD = 0.3
COMPARED_LINES = 10
# and of how many minutes, those which differ most, the whole text
COMPARED_MINUTES = 3
# below that (the mean of the stretches) the language counts as unsure and the video is skipped
MIN_LANGUAGE_PROBABILITY = 0.5
# whisper takes some languages for another one (Japanese for Korean): a video is transcribed in a language boat wants if
# that was heard at least so much, unless another one is as sure as boat wants it to keep it (SURE_PERCENT there)
MIN_WANTED_PROBABILITY = 0.25
SURE_PROBABILITY = 0.8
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


def unique_name(name, random_part=None):
    """client_name() with a random part, another one at each start: two clients started with the same name (copies of a
    notebook) would take the videos of each other for their own. Leaves room for the "-gpu0" of gpu_clients()."""
    return f"{client_name(name)[:50]}-{random_part or secrets.token_hex(3)}"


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


def spoken_languages(window_probabilities):
    """[(language, probability), ...], the most likely first, from the language probabilities of each stretch (such a
    list each): their mean. Empty when there was nothing to listen to."""
    sums = {}
    for probabilities in window_probabilities:
        for language, probability in probabilities:
            sums[language] = sums.get(language, 0.0) + probability
    return sorted(((language, total / len(window_probabilities)) for language, total in sums.items()),
                  key=lambda heard: heard[1], reverse=True)


def heard_text(heard):
    """ja 65 %, en 32 %, zh 3 %"""
    return ", ".join(f"{language} {probability * 100:.0f} %" for language, probability in heard[:3]) or "no speech"


def choose_language(heard, wanted):
    """(language, probability, None) to transcribe the video in, or (language or None, probability, reason) to skip it:
    [heard] as spoken_languages() gives it, [wanted] the languages boat wants (any if empty)."""
    if not heard:
        return None, 0.0, "no speech found"
    language, probability = heard[0]
    if not wanted:
        likely = heard[0] if probability >= MIN_LANGUAGE_PROBABILITY else None
    else:
        likely = next((each for each in heard if each[0] in wanted and each[1] >= MIN_WANTED_PROBABILITY), None)
        if language not in wanted and (probability >= SURE_PROBABILITY or likely is None and probability >= MIN_LANGUAGE_PROBABILITY):
            return language, probability, f"speaks {language}, wanted {', '.join(wanted)}"
    if likely is None:
        return None, 0.0, f"not sure which language it speaks ({heard_text(heard)})"
    return *likely, None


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


class Sound:
    """The [audio] of a video and where its speech is: [chunks] ({"start", "end"} in samples). Found once, by the cpu, for
    both the language and the transcription."""

    def __init__(self, audio, chunks):
        self.audio, self.chunks = audio, chunks

    def speech(self, chunks=None):
        """The audio of the [chunks] (default all) without what is between them."""
        import numpy as np

        parts = [self.audio[chunk["start"]:chunk["end"]] for chunk in (self.chunks if chunks is None else chunks)]
        return np.concatenate(parts) if parts else self.audio[:0]

    def stretches(self):
        """A few stretches of the speech, without the silence and music between it."""
        speech = self.speech()
        return [speech[start:end] for start, end in windows(len(speech))]


def find_speech(audio, **options):
    """The Sound of [audio], [options] are those of the voice detection of faster-whisper."""
    from faster_whisper.vad import VadOptions, get_speech_timestamps

    return Sound(audio, get_speech_timestamps(audio, VadOptions(**options)))


def in_video(chunks, segments):
    """The (start, end, text) [segments] with the times in the speech of the [chunks] turned into those in the video."""
    from faster_whisper.vad import SpeechTimestampsMap

    times = SpeechTimestampsMap(chunks, SAMPLING_RATE)
    return [(times.get_original_time(start), times.get_original_time(end, is_end=True), text) for start, end, text in segments]


def speech_windows(chunks, size=MAX_WINDOW_SAMPLES):
    """(start, end) of stretches of at most [size] samples in the speech of the [chunks], cut between chunks only: after
    the last long pause in the last third of a stretch, where a sentence most likely ends, else as late as possible."""
    ends = []
    for chunk in chunks:
        ends.append((ends[-1] if ends else 0) + chunk["end"] - chunk["start"])
    found, first, start = [], 0, 0
    while first < len(chunks):
        last = first
        while last + 1 < len(chunks) and ends[last + 1] - start <= size:
            last += 1
        if last + 1 < len(chunks):
            # the voice detection keeps 0.4 s of silence on both sides: only of a longer pause something is left out
            last = next((i for i in range(last, first - 1, -1)
                         if (chunks[i].get("pause") or chunks[i]["end"] < chunks[i + 1]["start"]) and (ends[i] - start) * 3 >= size * 2), last)
        found.append((start, ends[last]))
        first, start = last + 1, ends[last]
    return found


def unheard(segments, start, end):
    """The (from, to) seconds of the stretch from [start] to [end] to be transcribed again: all of it if the text of its
    [segments] repeats itself or is unlikely, else where whisper skipped speech, at its start, between two lines or at its end."""
    if not segments:
        return [(start, end)]
    text = "".join(segment.text for segment in segments).encode()
    if len(text) / len(zlib.compress(text)) > MAX_COMPRESSION_RATIO or segments[0].avg_logprob < MIN_LOG_PROBABILITY:
        return [(start, end)]
    gaps, heard = [], start
    for segment in segments:
        gaps.append((heard, min(segment.start, end)))
        heard = max(heard, segment.end)
    return [(first, last) for first, last in [*gaps, (heard, end)] if last - first > MAX_UNHEARD_SECONDS]


def keep_short_pauses(chunks, longest=KEPT_PAUSE_SAMPLES):
    """The speech [chunks] with the pauses up to [longest] samples between them put back, in front of the next one: what is
    said there too quietly for the voice detection isn't lost. "pause" marks the chunk before one, a good place to cut."""
    kept = [dict(chunk) for chunk in chunks]
    for chunk, following in zip(kept, kept[1:]):
        if 0 < following["start"] - chunk["end"] <= longest:
            following["start"] = chunk["end"]
            chunk["pause"] = True
    return kept


def free_gpu_memory(index=0, load=ctypes.CDLL):
    """The free bytes of the gpu [index] as CUDA (or HIP, for AMD) counts them, None if the driver can't tell. Asked of
    the driver and not of nvidia-smi, which numbers the gpus differently and doesn't know CUDA_VISIBLE_DEVICES."""
    free, total = ctypes.c_size_t(), ctypes.c_size_t()

    def check(status):
        if status != 0:
            raise OSError(f"the gpu driver answers {status}")

    def cuda():
        driver = load("libcuda.so.1")
        device, context = ctypes.c_int(), ctypes.c_void_p()
        check(driver.cuInit(0))
        check(driver.cuDeviceGet(ctypes.byref(device), index))
        # the context CTranslate2 uses too
        check(driver.cuDevicePrimaryCtxRetain(ctypes.byref(context), device))
        try:
            check(driver.cuCtxPushCurrent_v2(context))
            try:
                check(driver.cuMemGetInfo_v2(ctypes.byref(free), ctypes.byref(total)))
            finally:
                driver.cuCtxPopCurrent_v2(ctypes.byref(ctypes.c_void_p()))
        finally:
            driver.cuDevicePrimaryCtxRelease_v2(device)

    def hip(name):
        driver = load(name)
        check(driver.hipSetDevice(index))
        check(driver.hipMemGetInfo(ctypes.byref(free), ctypes.byref(total)))

    for ask in (cuda, lambda: hip("libamdhip64.so.7"), lambda: hip("libamdhip64.so")):
        try:
            ask()
            return free.value
        except (OSError, AttributeError) as error:
            log.debug("no free gpu memory: %s", error)
    return None


def without_counterpart(segments, others):
    """Those of the (start, end, text) [segments] during which none of the [others] is shown."""
    return [segment for segment in segments if segment[2].strip()
            and not any(min(segment[1], other[1]) > max(segment[0], other[0]) for other in others if other[2].strip())]


def compared_parts(segments, others, part_seconds):
    """(start in seconds, text of the [segments], text of the [others], letters alike) of each part of the video, the
    texts without punctuation."""
    def parts(lines):
        texts = {}
        for start, _, text in lines:
            part = int(start // part_seconds)
            texts[part] = texts.get(part, "") + "".join(letter for letter in text.lower() if letter.isalnum())
        return texts

    ours, theirs = parts(segments), parts(others)
    for part in sorted(ours.keys() | theirs.keys()):
        one, other = ours.get(part, ""), theirs.get(part, "")
        matcher = difflib.SequenceMatcher(None, one, other, autojunk=False)
        yield part * part_seconds, one, other, sum(block.size for block in matcher.get_matching_blocks())


def alike(segments, others):
    """How much of the text is the same in both, 0 to 1. Compared in parts of 5 minutes, so text at another time doesn't count."""
    parts = list(compared_parts(segments, others, 300))
    total = sum(len(one) + len(other) for _, one, other, _ in parts)
    return 2 * sum(same for *_, same in parts) / total if total else 1.0


def most_different(segments, others, count=COMPARED_MINUTES):
    """(start in seconds, text, other text) of the [count] minutes which differ most, the most different first."""
    minutes = [(len(one) + len(other) - 2 * same, start, one, other) for start, one, other, same in compared_parts(segments, others, 60)]
    return [(start, one, other) for different, start, one, other in sorted(minutes, key=lambda minute: -minute[0])[:count] if different]


def characters(segments):
    return sum(len(text.strip()) for _, _, text in segments)


def log_lines(what, segments):
    """The first COMPARED_LINES of the [segments] with their times, to listen to them in the video."""
    for start, _, text in segments[:COMPARED_LINES]:
        log.info("  %s %s %s", what, timestamp(start)[:8], text.strip())
    if len(segments) > COMPARED_LINES:
        log.info("  %s: %d more lines", what, len(segments) - COMPARED_LINES)


def batch_size(device, setting, free_memory=lambda: None):
    """WHISPER_BATCH if it is a number, else 1 (one after the other) on a cpu and with cuda as many as fit into the
    free_memory() left by the model, DEFAULT_GPU_BATCH if that isn't known."""
    try:
        return max(int(setting), 1)
    except (TypeError, ValueError):
        pass
    if device != "cuda":
        return 1
    free = free_memory()
    if free is None:
        log.info("the gpu doesn't tell its free memory")
        return DEFAULT_GPU_BATCH
    log.info("%.1f GB of gpu memory free", free / 1e9)
    return min(max((free - RESERVED_GPU_BYTES) // GPU_BYTES_PER_STRETCH, 1), MAX_GPU_BATCH)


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
        self.batch = batch_size(device, os.environ.get("WHISPER_BATCH"), lambda: free_gpu_memory(index))
        if self.batch > 1:
            log.info("transcribing %d stretches at once", self.batch)
        self.compare = int(os.environ.get("WHISPER_COMPARE") or 0)

    def prepare(self, audio, **options):
        """The Sound detect() and transcribe() take; needs no gpu, so it is done while another video is transcribed."""
        if self.batch == 1:
            return find_speech(audio, **options)
        # cut at short pauses too: each stretch transcribed at once has to end between words
        longest = (MAX_WINDOW_SAMPLES - KEPT_PAUSE_SAMPLES) / SAMPLING_RATE
        sound = find_speech(audio, max_speech_duration_s=longest, min_silence_duration_ms=160, **options)
        return Sound(audio, keep_short_pauses(sound.chunks))

    def detect(self, sound):
        """The spoken_languages() of the speech of [sound], heard in a few stretches spread over it (the start alone may
        be a song or a scene in another language)."""
        return spoken_languages([self.model.detect_language(audio=stretch)[2] for stretch in sound.stretches()])

    def transcribe(self, sound, language, keep_going):
        """The segments of [sound] spoken in [language], stops early when keep_going() turns false."""
        speech = sound.speech()
        log.info("transcribing in %s, %.0f minutes, %.0f of them speech", language,
                 len(sound.audio) / SAMPLING_RATE / 60, len(speech) / SAMPLING_RATE / 60)
        if not len(speech):
            return []
        started = time.monotonic()
        segments = self._transcribe(sound, speech, language, keep_going)
        if self.compare > 0 and self.batch > 1:
            self.compare -= 1
            try:
                self._compare(sound, segments, time.monotonic() - started, language, keep_going)
            except NotOurs:
                raise
            except Exception:
                # the subtitle is there already
                log.exception("the comparison failed")
        return segments

    def _transcribe(self, sound, speech, language, keep_going):
        while self.batch > 1:
            try:
                return in_video(sound.chunks, self._at_once(speech, speech_windows(sound.chunks), language, keep_going))
            except RuntimeError as error:
                if "out of memory" not in str(error).lower():
                    raise
                self.batch //= 2
                log.warning("the gpu has too little memory, transcribing %d at once from now on: %s", self.batch, error)
        return in_video(sound.chunks, self._one_by_one(speech, language, keep_going))

    def _compare(self, sound, segments, seconds, language, keep_going):
        """Logs how the [segments] of the batch differ from the video transcribed one after the other, as without a batch,
        and what a more sensitive voice detection adds to them. The subtitle stays the one of the batch."""
        started = time.monotonic()
        plain = find_speech(sound.audio)
        plain_segments = in_video(plain.chunks, self._one_by_one(plain.speech(), language, keep_going)) if plain.chunks else []
        missing, added = without_counterpart(plain_segments, segments), without_counterpart(segments, plain_segments)
        log.info("compared: batch %.0f s, %d characters; one by one %.0f s, %d characters; %.0f %% of the text alike, "
                 "%d lines only one by one, %d only in the batch", seconds, characters(segments), time.monotonic() - started,
                 characters(plain_segments), 100 * alike(segments, plain_segments), len(missing), len(added))
        # which of the two lost them
        silent = without_counterpart(missing, [(chunk["start"] / SAMPLING_RATE, chunk["end"] / SAMPLING_RATE, "speech")
                                               for chunk in sound.chunks])
        log_lines("only one by one, no speech for the voice detection", silent)
        log_lines("only one by one, skipped in the batch", [line for line in missing if line not in silent])
        log_lines("only in the batch", added)
        for start, ours, theirs in most_different(segments, plain_segments):
            log.info("  minute from %s, batch: %s", timestamp(start)[:8], ours)
            log.info("  minute from %s, one by one: %s", timestamp(start)[:8], theirs)

        sensitive = self.prepare(sound.audio, threshold=SENSITIVE_VAD_THRESHOLD)
        speech = sensitive.speech()
        more = without_counterpart(self._transcribe(sensitive, speech, language, keep_going) if len(speech) else [], segments)
        log.info("compared: a more sensitive voice detection finds %.0f s of speech instead of %.0f s, %d more lines, %d characters",
                 len(speech) / SAMPLING_RATE, len(sound.speech()) / SAMPLING_RATE, len(more), characters(more))
        log_lines("only when more sensitive", more)

    def _one_by_one(self, speech, language, keep_going, **options):
        segments, _ = self.model.transcribe(speech, language=language, beam_size=5, **options)
        done = []
        for segment in segments:
            if not keep_going():
                raise NotOurs()
            done.append((segment.start, segment.end, segment.text))
        return done

    def _at_once(self, speech, stretches, language, keep_going):
        """As _one_by_one, self.batch of the [stretches] of [speech] at a time. What came out badly is done again one
        by one, where faster-whisper checks the text and tries again if it has to."""
        from faster_whisper import BatchedInferencePipeline

        seconds = [(start / SAMPLING_RATE, end / SAMPLING_RATE) for start, end in stretches]
        found = [[] for _ in stretches]
        segments, _ = BatchedInferencePipeline(self.model).transcribe(
            speech, language=language, beam_size=5, without_timestamps=False, batch_size=self.batch,
            clip_timestamps=[{"start": start, "end": end} for start, end in seconds])
        starts = [start for start, _ in seconds]
        for segment in segments:
            if not keep_going():
                raise NotOurs()
            # seek is the start of its stretch in 1/100 s, rounded down
            found[bisect.bisect(starts, (segment.seek + 1.5) / 100) - 1].append(segment)
        done, again = [], 0.0
        for (start, end), heard in zip(seconds, found):
            redo = unheard(heard, start, end)
            lines = []
            if redo != [(start, end)]:
                lines = [(segment.start, min(segment.end, end), segment.text) for segment in heard if segment.start < end]
            for first, last in redo:
                again += last - first
                part = speech[int(first * SAMPLING_RATE):int(last * SAMPLING_RATE)]
                lines += [(first + begin, min(first + finish, last), text) for begin, finish, text in
                          self._one_by_one(part, language, keep_going, condition_on_previous_text=False) if first + begin < last]
            done += sorted(lines, key=lambda line: line[0])
        if again:
            log.info("%.0f s of %.0f s of speech transcribed again one by one", again, seconds[-1][1])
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

    def prepare(self, audio):
        """As Whisper.prepare."""
        return find_speech(audio)

    def detect(self, sound):
        """As Whisper.detect."""
        return spoken_languages([self.thread.submit(self._language, stretch).result() for stretch in sound.stretches()])

    def transcribe(self, sound, language, keep_going):
        """As Whisper.transcribe."""
        log.info("transcribing in %s, %.0f minutes", language, len(sound.audio) / SAMPLING_RATE / 60)
        done = []
        for chunks in speech_groups(sound.chunks, MLX_GROUP_SAMPLES):
            if not keep_going():
                raise NotOurs()
            segments = self.thread.submit(self._segments, sound.speech(chunks), language).result()
            done += in_video(chunks, [(segment["start"], segment["end"], segment["text"]) for segment in segments])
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
    """A video taken from boat with its heartbeat going, and its sound once fetched (or why that failed): what decode()
    makes of the FLAC of boat, the Sound with its speech."""

    def __init__(self, boat, job, keep_going=lambda: True):
        self.boat, self.job = boat, job
        heart = self.heart = Heartbeat(boat, job["id"])
        # without self: in a reference cycle the sound (hundreds of MB) would wait for the garbage collector, which
        # doesn't see its size and rarely runs, so that the sounds of many videos pile up
        self.keep_going = lambda: heart.ours() and keep_going()
        self._audio = None
        self._error = None

    def fetch(self, decode, sleep=time.sleep, clock=time.monotonic):
        try:
            flac = with_retries(lambda: self.boat.audio(self.job["id"], self.keep_going, sleep), self.keep_going, sleep, clock)
            self._audio = decode(flac)
        except Exception as error:
            self._error = error
        return self

    def audio(self, decode, sleep=time.sleep, clock=time.monotonic):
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


def work_on(boat, job, whisper, decode, sleep=time.sleep, clock=time.monotonic, prepared=None,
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
        heard = whisper.detect(audio)
        log.info("spoken: %s", heard_text(heard))
        model = getattr(whisper, "model_name", None)
        language, probability, reason = choose_language(heard, job.get("languages") or [])
        if reason is not None:
            log.info("%s skipped: %s", job["relativePath"], reason)
            # boat words the reason itself when it is told the language
            retried(lambda: boat.skip(job["id"], language, None if language else reason, probability, model))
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


def run(boat, whisper, poll_seconds, running, decode=None, prefetch=False, idle_attempts=0,
        unreachable_seconds=300, clock=time.monotonic):
    """Works on one video after the other; with [prefetch] the sound of the next one is fetched while one is
    transcribed and its speech found, so that a gpu doesn't wait for either. With [idle_attempts] it ends once boat had no video
    that many times in a row, or couldn't be reached for [unreachable_seconds]."""
    decode = decode or (lambda flac: whisper.prepare(decode_audio(flac)))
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


def log_gpus(run=subprocess.run):
    """Logs the NVIDIA gpus of the machine, also those CTranslate2 can't use; nothing without nvidia-smi."""
    try:
        listed = run(["nvidia-smi", "-L"], capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.SubprocessError) as error:
        log.debug("no nvidia-smi: %s", error)
        return
    for line in (listed.stdout or listed.stderr).strip().splitlines():
        log.info("%s", line)


def cpu_times():
    """(busy, all) ticks of all cores since the machine started, None where /proc doesn't tell (not Linux)."""
    try:
        with open("/proc/stat") as stat:
            ticks = [int(value) for value in stat.readline().split()[1:9]]
        # the 4th and 5th are idle and waiting for a disk
        return sum(ticks) - ticks[3] - ticks[4], sum(ticks)
    except (OSError, ValueError, IndexError):
        return None


def cpu_text(before, after):
    """", cpu 35 % of 4 cores" between two cpu_times()."""
    if not before or not after or after[1] <= before[1]:
        return ""
    return f", cpu {100 * (after[0] - before[0]) / (after[1] - before[1]):.0f} % of {os.cpu_count()} cores"


def log_gpu_use(lines, seconds, clock=time.monotonic, cpu=cpu_times):
    """Logs every [seconds] how busy each gpu was: [lines] are "index, use in %, memory in MB" of nvidia-smi, one a second for
    each gpu. The mean alone doesn't tell a gpu which is half busy from one which waits half of the time."""
    samples, started, cpu_before = {}, clock(), cpu()
    for line in lines:
        try:
            index, use, memory = (int(value) for value in line.split(","))
        except ValueError:
            continue  # "[N/A]", or an error of the driver
        samples.setdefault(index, []).append((use, memory))
        if clock() - started < seconds:
            continue
        cpu_now = cpu()
        for gpu, values in sorted(samples.items()):
            uses = [use for use, _ in values]
            log.info("gpu %d busy %.0f %% on average, idle (below 10 %%) %.0f %% of the time, full (from 90 %%) %.0f %%, %.1f GB used%s",
                     gpu, sum(uses) / len(uses), 100 * sum(use < 10 for use in uses) / len(uses),
                     100 * sum(use >= 90 for use in uses) / len(uses), max(memory for _, memory in values) * 1.048576 / 1000,
                     cpu_text(cpu_before, cpu_now))
        samples, started, cpu_before = {}, clock(), cpu_now


def watch_gpus(seconds, start=subprocess.Popen):
    """log_gpu_use() in the background until the client ends, nothing without nvidia-smi."""
    try:
        watched = start(["nvidia-smi", "--query-gpu=index,utilization.gpu,memory.used", "--format=csv,noheader,nounits", "-l", "1"],
                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    except OSError as error:
        log.debug("no nvidia-smi: %s", error)
        return
    atexit.register(watched.terminate)
    threading.Thread(target=log_gpu_use, args=(watched.stdout, seconds), name="gpu use", daemon=True).start()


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
    log_gpus()
    device = os.environ.get("WHISPER_DEVICE", "auto")
    if device == "auto":
        device = auto_device()
    name = unique_name(os.environ.get("CLIENT_NAME") or socket.gethostname())
    log.info("this client is %s", name)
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
    gpu_log_seconds = int(os.environ.get("GPU_LOG_SECONDS") or 60)
    if device == "cuda" and gpu_log_seconds > 0:
        watch_gpus(gpu_log_seconds)
    # joined with a timeout, so that the main thread still takes the signals
    while any(thread.is_alive() for thread in threads):
        for thread in threads:
            thread.join(1)


if __name__ == "__main__":
    main()
