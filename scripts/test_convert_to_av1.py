"""The subtitles of convert-to-av1.py, without ffmpeg: python3 -m unittest discover -s scripts"""
import argparse
import contextlib
import importlib.util
import io
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("convert_to_av1", Path(__file__).with_name("convert-to-av1.py"))
convert = importlib.util.module_from_spec(spec)
spec.loader.exec_module(convert)

CUE = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"


def command(subtitles, embedded=(), sample=None):
    info = {"streams": [{"codec_type": "video", "height": 1080}] + [{"codec_type": "subtitle", "codec_name": c} for c in embedded],
            "format": {"duration": "60.5"}}
    args = argparse.Namespace(sample=sample, sample_start=600, crf=30, preset=None)
    return convert.build_command(Path("Movie.mp4"), Path("out.mkv"), info, args, subtitles)


class SubtitleNameTest(unittest.TestCase):
    def test_language_and_flags(self):
        for name, expected in {
            "Movie.srt": (None, []),
            "Movie.en.srt": ("en", []),
            "movie.ENG.SRT": ("eng", []),
            "Movie.en.sdh.srt": ("en", ["hearing_impaired"]),
            "Movie.de.forced.srt": ("de", ["forced"]),
        }.items():
            self.assertEqual(expected, convert.parse_subtitle_name(name, "Movie"), name)

    def test_files_of_other_videos(self):
        for name in ("Movie 2.en.srt", "Movie.part2.en.srt", "Movie.dup1.srt", "Movie.en.ass", "Movie.mp4", "Other.en.srt"):
            self.assertIsNone(convert.parse_subtitle_name(name, "Movie"), name)


class ExternalSubtitlesTest(unittest.TestCase):
    def test_leaves_out_what_would_break_the_conversion(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stderr(io.StringIO()):
            root = Path(folder)
            (root / "Movie.en.srt").write_text(CUE)
            (root / "Movie.es.srt").write_bytes(CUE.replace("Hello", "Ma\u00f1ana").encode("latin-1"))
            (root / "Movie.it.srt").write_text("")
            self.assertEqual([(root / "Movie.en.srt", "en", [])], convert.external_subtitles(root / "Movie.mp4"))


class CommandTest(unittest.TestCase):
    def test_tracks_follow_the_embedded_ones(self):
        text = " ".join(command([(Path("Movie.en.srt"), "en", []), (Path("Movie.de.forced.srt"), "de", ["forced"])], ["subrip"]))
        self.assertIn("-t 60.5 -i Movie.en.srt -t 60.5 -i Movie.de.forced.srt", text)
        self.assertIn("-map 0:s? -map 1:s:0 -map 2:s:0", text)
        self.assertIn("-metadata:s:s:1 language=eng -disposition:s:1 0", text)
        self.assertIn("-metadata:s:s:2 language=ger -disposition:s:2 forced", text)

    def test_only_mp4_text_is_converted(self):
        text = " ".join(command([], ["subrip", "mov_text"]))
        self.assertIn("-c:s copy -c:s:1 srt", text)
        self.assertNotIn("-c:s:0", text)

    def test_sample_starts_the_subtitles_with_the_video(self):
        self.assertIn("-ss 600 -i Movie.en.srt -t 120", " ".join(command([(Path("Movie.en.srt"), "en", [])], sample=120)))


if __name__ == "__main__":
    unittest.main()
