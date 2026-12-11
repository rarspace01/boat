package boat.utilities

import java.io.File
import java.io.FileInputStream
import java.util.*

object PropertiesHelper {
    private val logger by LoggerDelegate()

    const val PROPERTIY_FILE: String = "boat.cfg"
    const val PROPERTIY_FILE_DEFAULT: String = "boat.default.cfg"
    const val VERSION_FILE: String = "version.properties"
    const val CONFIG_FILE_PROPERTY: String = "boat.config"

    val version: String?
        get() = runCatching {
            PropertiesHelper::class.java.classLoader.getResourceAsStream(VERSION_FILE)?.use { inputStream ->
                Properties().apply { load(inputStream) }.getProperty("version")
            } ?: "version-missing"
        }.onFailure { logger.warn("could not read {}: {}", VERSION_FILE, it.message) }.getOrNull()

    fun getProperty(propname: String, default: String? = null): String? {
        System.getenv(propname)?.let { return it }

        val value = currentProperties()?.getProperty(propname)
        if (value == null) logger.debug("'{}' not found, using '{}'", propname, default)
        return value ?: default
    }

    /** The settings file as last checked, for which path and when. */
    private class CheckedFile(val configPath: String, val checkedAtNanos: Long, val properties: Properties?)

    @Volatile
    private var checkedFile: CheckedFile? = null

    /**
     * How long the file isn't looked at again: the settings are read for every url and rclone command, each look at the
     * file costs three file system calls. A changed file is still read again within this time.
     */
    @Volatile
    internal var recheckIntervalNanos: Long = java.util.concurrent.TimeUnit.SECONDS.toNanos(2)

    private fun currentProperties(): Properties? {
        val configPath = System.getProperty(CONFIG_FILE_PROPERTY) ?: PROPERTIY_FILE
        val now = System.nanoTime()
        checkedFile?.takeIf { it.configPath == configPath && now - it.checkedAtNanos < recheckIntervalNanos }?.let { return it.properties }
        val properties = propertyFile?.let { path -> loadedProperties(File(path)) }
        checkedFile = CheckedFile(configPath, now, properties)
        return properties
    }

    /** The file as read last time, read again when it changed (path, time or size). */
    private class LoadedFile(val path: String, val lastModified: Long, val length: Long, val properties: Properties)

    @Volatile
    private var loaded: LoadedFile? = null

    private fun loadedProperties(file: File): Properties? {
        val current = loaded
        val path = file.absolutePath
        val lastModified = file.lastModified()
        val length = file.length()
        if (current != null && current.path == path && current.lastModified == lastModified && current.length == length) return current.properties
        return runCatching { FileInputStream(file).use { Properties().apply { load(it) } } }
            .onSuccess { loaded = LoadedFile(path, lastModified, length, it) }
            .getOrNull()
    }

    /** For settings the application can't work without, so a missing one fails at startup with a clear message. */
    fun requireProperty(propname: String): String =
        getProperty(propname)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("'$propname' is not set, set it in $PROPERTIY_FILE or as environment variable")

    /**
     * [PROPERTIY_FILE_DEFAULT] only documents the settings, its dummy values must not count as set. The system property
     * `boat.config` names another file (the offline tests use their own).
     */
    private val propertyFile: String?
        get() = (System.getProperty(CONFIG_FILE_PROPERTY) ?: PROPERTIY_FILE).takeIf { File(it).isFile }
}
