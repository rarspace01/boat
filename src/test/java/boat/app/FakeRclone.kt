package boat.app

import java.io.File

/**
 * A shell script standing in for rclone: the remote is the folder [drive], every path is taken relative to it (the
 * tests use `RCLONEDIR = .`). It knows the commands boat runs: `version`, `about`, `lsjson` (`--stat`, listings with
 * `--max-depth 1`, `--recursive`, `--files-only`, `--dirs-only`), `copyurl` (writes the url into the file instead of
 * downloading it), `copyto`, `moveto`, `deletefile` and `rmdir`. The arguments of every call are added to [calls]. With
 * [failUploads] every `copyurl` fails.
 */
class FakeRclone(val drive: File, dir: File) {

    private val log = File(dir, "rclone-calls.txt")
    private val failUploadsMarker = File(dir, "fail-copyurl")

    val path: String = File(dir, "rclone").apply {
        writeText(script())
        setExecutable(true)
    }.path

    val calls: List<String> get() = if (log.exists()) log.readLines() else emptyList()

    /** Whether `copyurl` fails, like a drive which is full or a link of the hoster which expired. */
    var failUploads: Boolean
        get() = failUploadsMarker.exists()
        set(fail) {
            if (fail) failUploadsMarker.writeText("") else failUploadsMarker.delete()
        }

    fun clear() {
        failUploads = false
        log.delete()
        drive.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun script() = """
        |#!/bin/sh
        |echo "$@" >> '${log.path}'
        |cd '${drive.path}' || exit 1
        |stat=no; recursive=no; only=""; command=""
        |for argument in "$@"; do
        |  case "${'$'}argument" in
        |    --stat) stat=yes ;;
        |    --recursive) recursive=yes ;;
        |    --files-only) only=f ;;
        |    --dirs-only) only=d ;;
        |    version|about|lsjson|copyurl|copyto|moveto|deletefile|rmdir) [ -z "${'$'}command" ] && command=${'$'}argument ;;
        |  esac
        |done
        |for argument in "$@"; do previous=${'$'}last; last=${'$'}argument; done
        |entry() {
        |  if [ -d "${'$'}1" ]; then echo "{\"Path\":\"${'$'}2\",\"Name\":\"${'$'}(basename "${'$'}1")\",\"Size\":-1,\"IsDir\":true}"
        |  else echo "{\"Path\":\"${'$'}2\",\"Name\":\"${'$'}(basename "${'$'}1")\",\"Size\":${'$'}(wc -c < "${'$'}1" | tr -d ' '),\"IsDir\":false}"; fi
        |}
        |case "${'$'}command" in
        |  version) echo "rclone v1.99.0-fake" ;;
        |  about) echo '{"total":1000000000000,"used":0,"free":1000000000000}' ;;
        |  lsjson)
        |    if [ "${'$'}stat" = yes ]; then
        |      [ -e "${'$'}last" ] || { echo "ERROR : object not found" >&2; exit 3; }
        |      entry "${'$'}last" "${'$'}(basename "${'$'}last")"; exit 0
        |    fi
        |    [ -d "${'$'}last" ] || { echo "ERROR : error listing: directory not found" >&2; exit 3; }
        |    depth="-maxdepth 1"; [ "${'$'}recursive" = yes ] && depth=""
        |    type=""; [ -n "${'$'}only" ] && type="-type ${'$'}only"
        |    base=${'$'}{last%/}
        |    printf '['; separator=""
        |    find "${'$'}base" -mindepth 1 ${'$'}depth ${'$'}type | sort | while IFS= read -r file; do
        |      printf '%s' "${'$'}separator"; entry "${'$'}file" "${'$'}{file#${'$'}base/}" | tr -d '\n'; separator=","
        |    done
        |    echo ']' ;;
        |  copyurl)
        |    [ -e '${failUploadsMarker.path}' ] && { echo "ERROR : failed to copy url" >&2; exit 1; }
        |    mkdir -p "${'$'}(dirname "${'$'}last")" && printf '%s' "${'$'}previous" > "${'$'}last" ;;
        |  copyto) mkdir -p "${'$'}(dirname "${'$'}last")" && cp "${'$'}previous" "${'$'}last" ;;
        |  moveto) mkdir -p "${'$'}(dirname "${'$'}last")" && mv "${'$'}previous" "${'$'}last" ;;
        |  deletefile) rm "${'$'}last" ;;
        |  rmdir) rmdir "${'$'}last" ;;
        |  *) echo "fake rclone doesn't know: $@" >&2; exit 1 ;;
        |esac
        |""".trimMargin()
}
