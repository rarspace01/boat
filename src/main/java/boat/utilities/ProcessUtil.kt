package boat.utilities

object ProcessUtil {
    val isRcloneInstalled: Boolean
        get() = RcloneUploader().isInstalled()
}
