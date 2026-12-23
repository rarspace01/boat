package boat.subtitles

import boat.core.LoggerDelegate

/** Runs the programs which change a video. They get their arguments directly, there is no shell. */
internal object MediaTool {
    private val logger by LoggerDelegate()

    class Answer(val exit: Int, val output: String)

    /** Null if [command] can't be run. It is never killed, it may be writing a video. */
    fun run(command: List<String>): Answer? = try {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.bufferedReader().readText()
        Answer(process.waitFor(), output.trim())
    } catch (e: Exception) {
        logger.warn("{} can't be run: {}", command.first(), e.message)
        null
    }
}
