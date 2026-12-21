#!/usr/bin/env python3
"""A transcription client of boat: takes a video without subtitles from boat, transcribes its speech with
faster-whisper and uploads the subtitle, which boat writes next to the video. Runs until stopped, several clients
can work in parallel, each on another video. boat says which spoken languages it wants (SUBTITLE_LANGUAGES, English by
default): the client listens to a few stretches of speech first and skips a video which speaks another one.

Settings (environment):
  BOAT_URL          boat as the client reaches it, e.g. https://boat.example.org (the api is below /boat/api/transcription)
  BOAT_USER         a user with the role TRANSCRIBER (admin page: "Add transcription client")
  BOAT_PASSWORD     its password; the client gets the sound of the videos from boat as well
  CLIENT_NAME       tells several clients of one user apart, default: the host name
  WHISPER_MODEL     default large-v3-turbo; small or medium are faster on a cpu
  WHISPER_DEVICE    auto (default), cpu or cuda (NVIDIA, and AMD with the ROCm build of CTranslate2)
  WHISPER_COMPUTE   default: int8 on a cpu, float16 on a gpu
  WHISPER_THREADS   cpu threads, default: all
  POLL_SECONDS      how long to wait when there is nothing to do, default 60
"""
import base64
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

log = logging.getLogger("transcriber")


class NotOurs(Exception):
    """boat gave the video to another client (this one was silent too long) or it was cleared."""


class Boat:
    """The api of boat, see TranscriptionApiController."""

    def __init__(self, url, user, password, client, timeout=60):
        self.url = url.rstrip("/")
        self.client = client
        self.timeout = timeout
        self.authorization = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()

    def _post(self, path, params=None, body=b"", content_type="application/x-www-form-urlencoded"):
        query = urllib.parse.urlencode({"client": self.client, **(params or {})})
        request = urllib.request.Request(f"{self.url}{API}{path}?{query}", data=body, method="POST")
        request.add_header("Authorization", self.authorization)
        request.add_header("Content-Type", content_type)
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.read()

    def claim(self):
        """The next video {"id", "relativePath", "languages"}, None if there is nothing to do."""
        status, body = self._post("/claim")
        if status == 204:
            return None
        if status != 200:
            raise RuntimeError(f"claim: HTTP {status} {body[:200]!r}")
        return json.loads(body)

    def audio(self, job_id, keep_going=lambda: True, sleep=time.sleep):
        """The sound of the video as 16 kHz mono FLAC, boat extracts it with ffmpeg as it sends it (minutes for a film).
        Waits for its turn while boat is busy with others; a connection boat broke off (ffmpeg failed midway) raises."""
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
                    raise NotOurs()
                if error.code != 429:
                    raise RuntimeError(f"audio: HTTP {error.code} {body}")
                pause = int(error.headers.get("Retry-After") or 60)
                if waited >= MAX_AUDIO_WAIT_SECONDS or not keep_going():
                    raise RuntimeError("audio: boat stayed busy")
                log.info("boat is busy with the sound of other videos, asking again in %s s", pause)
                sleep(pause)
                waited += pause

    def heartbeat(self, job_id):
        status, body = self._post(f"/{job_id}/heartbeat")
        if status == 409:
            raise NotOurs()
        if status != 204:
            raise RuntimeError(f"heartbeat: HTTP {status} {body[:200]!r}")

    def result(self, job_id, srt, language):
        """The file name boat wrote, None if boat didn't take it (the reason is logged)."""
        status, body = self._post(f"/{job_id}/result", {"language": language}, srt.encode("utf-8"), "application/x-subrip")
        if status == 200:
            return json.loads(body)["fileName"]
        if status == 409:
            raise NotOurs()
        log.warning("boat didn't take the subtitle: HTTP %s %s", status, body[:300].decode("utf-8", "replace"))
        return None

    def skip(self, job_id, language, reason=None):
        """The video speaks [language], not one boat wants (None: no speech, or not sure which), it isn't transcribed."""
        params = {"language": language or ""}
        if reason:
            params["reason"] = reason[:300]
        status, body = self._post(f"/{job_id}/skip", params)
        if status == 409:
            raise NotOurs()
        if status != 204:
            raise RuntimeError(f"skip: HTTP {status} {body[:200]!r}")

    def fail(self, job_id, error):
        self._post(f"/{job_id}/fail", {"error": str(error)[:300]})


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


class Whisper:
    """faster-whisper, the model is loaded once."""

    def __init__(self):
        from faster_whisper import WhisperModel

        device = os.environ.get("WHISPER_DEVICE", "auto")
        if device == "auto":
            try:
                import ctranslate2
                # the ROCm build of CTranslate2 (Dockerfile.rocm) has the AMD gpus as "cuda" too
                device = "cuda" if ctranslate2.get_cuda_device_count() > 0 else "cpu"
            except Exception:
                device = "cpu"
        compute = os.environ.get("WHISPER_COMPUTE") or ("float16" if device == "cuda" else "int8")
        model = os.environ.get("WHISPER_MODEL", "large-v3-turbo")
        log.info("loading %s on %s (%s)", model, device, compute)
        self.model = WhisperModel(model, device=device, compute_type=compute, cpu_threads=int(os.environ.get("WHISPER_THREADS", "0")))

    def detect(self, audio):
        """(language, probability, text) of the speech of [audio], heard in a few stretches spread over it (the start
        alone may be a song or a scene in another language); language None if there is no speech."""
        import numpy as np
        from faster_whisper.vad import VadOptions, collect_chunks, get_speech_timestamps

        chunks, _ = collect_chunks(audio, get_speech_timestamps(audio, VadOptions()))
        speech = np.concatenate(chunks, axis=0) if chunks else audio[:0]
        found = []
        for start, end in windows(len(speech)):
            _, _, probabilities = self.model.detect_language(audio=speech[start:end])
            found.append(probabilities)
        return spoken_language(found)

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


def work_on(boat, job, whisper, decode=decode_audio):
    """Transcribes one video in a language boat wants, with a heartbeat to boat while it works. The file name written,
    or None (skipped, failed or no longer ours)."""
    stop = threading.Event()
    lost = threading.Event()

    def beat():
        while not stop.wait(HEARTBEAT_SECONDS):
            try:
                boat.heartbeat(job["id"])
            except NotOurs:
                lost.set()
                return
            except Exception as error:
                # boat may restart, the video stays ours for 10 minutes
                log.warning("heartbeat failed: %s", error)

    heart = threading.Thread(target=beat, daemon=True)
    heart.start()
    started = time.monotonic()
    try:
        log.info("transcribing %s", job["relativePath"])
        audio = decode(boat.audio(job["id"], lambda: not lost.is_set()))
        language, probability, heard = whisper.detect(audio)
        log.info("spoken: %s", heard)
        skip = check_language(language, probability, heard, job.get("languages") or [])
        if skip is not None:
            reported, reason = skip
            log.info("%s skipped: %s", job["relativePath"], reason or f"speaks {language}, wanted {', '.join(job['languages'])}")
            boat.skip(job["id"], reported, reason)
            return None
        segments = whisper.transcribe(audio, language, lambda: not lost.is_set())
        if lost.is_set():
            raise NotOurs()
        file_name = boat.result(job["id"], to_srt(segments), language)
        log.info("%s written in %.0f minutes", file_name, (time.monotonic() - started) / 60)
        return file_name
    except NotOurs:
        log.warning("%s was given to another client, dropped", job["relativePath"])
        return None
    except Exception as error:
        log.exception("transcription of %s failed", job["relativePath"])
        boat.fail(job["id"], f"{type(error).__name__}: {error}")
        return None
    finally:
        stop.set()


def run(boat, whisper, poll_seconds, running, decode=decode_audio):
    while running():
        try:
            job = boat.claim()
        except Exception as error:
            log.warning("boat can't be reached: %s", error)
            job = None
        if job is None:
            for _ in range(poll_seconds):
                if not running():
                    return
                time.sleep(1)
            continue
        work_on(boat, job, whisper, decode)


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    boat = Boat(
        os.environ["BOAT_URL"], os.environ["BOAT_USER"], os.environ["BOAT_PASSWORD"],
        client_name(os.environ.get("CLIENT_NAME") or socket.gethostname()),
    )
    whisper = Whisper()
    stopping = threading.Event()
    # stops after the video being worked on, if it is given the time (docker stop -t); else boat gives the video to the next client
    signal.signal(signal.SIGTERM, lambda *_: stopping.set())
    signal.signal(signal.SIGINT, lambda *_: stopping.set())
    run(boat, whisper, int(os.environ.get("POLL_SECONDS", "60")), lambda: not stopping.is_set())


if __name__ == "__main__":
    main()
