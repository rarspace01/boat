package boat.transfer

enum class TransferStatus(val string: String) {
    NONE("\uD83C\uDD93"), UNKNOWN("⁉"), ADDED("➕"), ADDED_TO_MULTIHOSTER("\uD83C\uDFE0➕"), DOWNLOADING_TO_MULTIHOSTER("\uD83C\uDFE0⬇️"), UPLOADING_TO_MULTIHOSTER(
        "\uD83C\uDFE0⬆️"
    ),
    READY_TO_BE_DOWNLOADED("\uD83C\uDFE0✔"), UPLOADING_TO_DRIVE("☁️⬆️"),
    // finished at the multifilehoster, which has not enough traffic left to download it
    WAITING_FOR_TRAFFIC("\uD83C\uDFE0⏳"),
    // the download from the multifilehoster to the drive failed too often, the files stay on the multifilehoster
    UPLOAD_TO_DRIVE_FAILED("☁️⛔"), ERROR("⚠⛔"), SERVER_ERROR("\uD83D\uDCBB\uD83D\uDC1B"), DELETED(
        "\uD83E\uDDF9"
    )

    ;

    /** The final error, not [SERVER_ERROR] which is retried. See [TransferLifecycle] for what follows what. */
    fun isError(): Boolean = this == ERROR
}
