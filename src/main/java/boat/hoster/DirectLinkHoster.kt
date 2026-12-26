package boat.hoster

/**
 * A "hoster" of files which are ready at their source, with links that need no multifilehoster. It gets the links it
 * [takes] and nothing else: no torrent goes to it, so its traffic and slots don't count for the queue ([HosterGateway]).
 */
interface DirectLinkHoster : MultifileHoster {
    fun takes(uri: String): Boolean
}
