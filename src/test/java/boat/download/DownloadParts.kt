package boat.download

import boat.core.BoatSettings
import boat.hoster.HosterGateway
import boat.hoster.MultifileHoster
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.library.RcloneUploader
import boat.media.MediaProxyService
import boat.transfer.TransferService

/** The parts of the download built from their collaborators, as Spring wires them in the application. */
internal class DownloadParts(
    multifileHosters: List<MultifileHoster>,
    transferService: TransferService,
    cloudService: CloudService,
    libraryIndex: LibraryIndex,
    mediaProxyService: MediaProxyService,
    rcloneUploader: RcloneUploader = RcloneUploader(),
    settings: BoatSettings = BoatSettings(),
) {
    val hosters = HosterGateway(multifileHosters)
    val commands = TransferCommands(hosters, transferService, mediaProxyService)
    val sync = TransferSync(hosters, transferService)
    val uploader = DriveUploader(hosters, transferService, cloudService, libraryIndex, mediaProxyService, rcloneUploader, settings)
}
