package boat.web

import boat.transfer.Transfer
import boat.web.html.sourceComment
import kotlinx.html.FlowContent
import kotlinx.html.br
import kotlinx.html.small

/** The line of the transfer on the info page, the ids are in a comment. Names come from search engines and hosters, kotlinx.html escapes them. */
fun FlowContent.transferEntry(transfer: Transfer) = with(transfer) {
    br()
    +"["
    sourceComment(" ID:[$id]RID:[$remoteId]MID:[$remoteMediaId]MT:[$mediaType] ")
    +"$name"
    // the remote media id (e.g. tmdb-27205) next to the name, so it can be checked on the info page
    remoteMediaId?.takeIf { it.isNotBlank() }?.let { +" "; small { +"($it)" } }
    +(",🏠${source.take(1)},${transferStatus.string},$type,$percentageString" + printSize())
    sourceComment(" MSG: $feedbackMessage ")
    +(printDuration() + printSpeed())
    sourceComment(" ,$updated ")
    +"]"
}
