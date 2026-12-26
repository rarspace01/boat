package boat.core

data class TorrentFile(
    var id: String? = null,
    var name: String? = null,
    var filesize: Long = 0,
    var url: String = "",
    /** The text of a file boat made itself (a converted subtitle), it is written instead of the [url]. */
    var content: String? = null,
)
