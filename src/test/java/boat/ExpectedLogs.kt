package boat

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * The errors [source] logs while [block] runs. For tests which provoke a failure: its stack trace is asserted instead of
 * printed into the test output, where it looks like a problem. Everything else is still logged.
 */
fun expectedErrors(source: Class<*>, block: () -> Unit): List<ILoggingEvent> {
    val logger = LoggerFactory.getLogger(source.name) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    val wasAdditive = logger.isAdditive
    logger.addAppender(appender)
    logger.isAdditive = false
    try {
        block()
    } finally {
        logger.isAdditive = wasAdditive
        logger.detachAppender(appender)
    }
    return appender.list.filter { it.level.isGreaterOrEqual(Level.WARN) }
}
