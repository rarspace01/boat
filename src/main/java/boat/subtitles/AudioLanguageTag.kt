package boat.subtitles

import boat.core.LoggerDelegate
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Writes the spoken language into the first audio track of a video, the one the transcription clients listen to, for
 * Plex, VLC and the like. Only a track without a language gets one, what a file tells is never replaced. The file is
 * changed in place, nothing is copied: a mkv by `mkvpropedit`, a mp4 by the two bytes its track has for the language.
 * An avi has no place for it players read.
 *
 * A mkv track without the language element counts as English (the default of Matroska, ffprobe tells it like that): it
 * can't be told from one tagged as English and is left alone.
 */
class AudioLanguageTag(private val mkvpropedit: String = "mkvpropedit", private val ffprobe: String = "ffprobe") {

    /** Tags [video] as speaking [language] (a two letter code). False if it was left as it is. */
    fun write(video: File, language: String): Boolean = when (video.extension.lowercase()) {
        "mkv" -> isUntaggedMkv(video) && editMkv(video, language)
        "mp4", "m4v", "mov" -> editMp4(video, language)
        else -> false
    }

    private fun isUntaggedMkv(video: File): Boolean {
        val (exit, output) = run(ffprobe, "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=index:stream_tags=language", "-of", "csv=p=0", video.absolutePath)
            ?: return false
        // "1" without a language, "1,jpn" with one
        return exit == 0 && output.trim().trimEnd(',').toIntOrNull() != null
    }

    private fun editMkv(video: File, language: String): Boolean {
        val (exit, output) = run(mkvpropedit, video.absolutePath, "--edit", "track:a1", "--set", "language=$language") ?: return false
        // 1: done, with warnings
        if (exit > 1) logger.warn("the language of {} can't be written: {}", video, output.trim().takeLast(MAX_ERROR_LENGTH))
        return exit <= 1
    }

    /** The exit code and the output of [command], null if it can't be run. It is never killed: it may be writing the video. */
    private fun run(vararg command: String): Pair<Int, String>? = try {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(1, TimeUnit.HOURS)
        process.exitValue() to output
    } catch (e: Exception) {
        logger.warn("{} can't be run, the language isn't written into the video: {}", command.first(), e.message)
        null
    }

    private fun editMp4(video: File, language: String): Boolean {
        val code = runCatching { Locale.of(language).isO3Language }.getOrNull()?.takeIf { it.length == 3 && it.all { c -> c in 'a'..'z' } } ?: return false
        val position = RandomAccessFile(video, "r").use { untaggedLanguage(it) } ?: return false
        RandomAccessFile(video, "rw").use { file ->
            file.seek(position)
            file.writeShort(code.fold(0) { packed, c -> (packed shl 5) or (c.code - 0x60) })
        }
        return true
    }

    private class Box(val type: String, val start: Long, val end: Long)

    /** Where the first audio track of [file] has its language (15 bits in `mdhd`), null if there is none or it has a language. */
    private fun untaggedLanguage(file: RandomAccessFile): Long? {
        val movie = boxes(file, 0, file.length()).firstOrNull { it.type == "moov" } ?: return null
        val media = boxes(file, movie).filter { it.type == "trak" }
            .mapNotNull { track -> boxes(file, track).firstOrNull { it.type == "mdia" } }
            .map { boxes(file, it).toList() }
            .firstOrNull { boxes -> boxes.any { it.type == "hdlr" && handler(file, it) == "soun" } } ?: return null
        // the extended language counts instead of the one in mdhd
        if (media.any { it.type == "elng" }) return null
        val header = media.firstOrNull { it.type == "mdhd" } ?: return null
        file.seek(header.start)
        // version and flags, created, modified, timescale, duration: the times have 64 bits in version 1
        val position = header.start + if (file.readUnsignedByte() == 1) 32 else 20
        if (position + 2 > header.end) return null
        file.seek(position)
        return position.takeIf { file.readUnsignedShort() in UNTAGGED }
    }

    private fun handler(file: RandomAccessFile, box: Box): String? {
        if (box.start + 12 > box.end) return null
        file.seek(box.start + 8)
        return type(file)
    }

    private fun boxes(file: RandomAccessFile, parent: Box) = boxes(file, parent.start, parent.end)

    /** The boxes from [start] to [end], up to the first broken one. */
    private fun boxes(file: RandomAccessFile, start: Long, end: Long): Sequence<Box> = sequence {
        var position = start
        while (position + 8 <= end) {
            file.seek(position)
            val shortSize = file.readInt().toLong() and 0xffffffffL
            val type = type(file)
            val header = if (shortSize == 1L) 16 else 8
            if (position + header > end) break
            val size = when (shortSize) {
                0L -> end - position
                1L -> file.readLong()
                else -> shortSize
            }
            if (size < header || size > end - position) break
            yield(Box(type, position + header, position + size))
            position += size
        }
    }

    private fun type(file: RandomAccessFile): String = ByteArray(4).also(file::readFully).toString(Charsets.ISO_8859_1)

    companion object {
        private val logger by LoggerDelegate()
        private const val MAX_ERROR_LENGTH = 300
        /** "und" and the "unspecified" of QuickTime. */
        private val UNTAGGED = setOf(0x55C4, 0x7FFF)
    }
}
