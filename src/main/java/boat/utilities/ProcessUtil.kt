package boat.utilities

object ProcessUtil {
    val isRcloneInstalled: Boolean
        get() = boat.library.RcloneClient().isInstalled()
}
