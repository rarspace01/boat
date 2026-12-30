package boat.releases

/**
 * How versions of the same video are ranked if they should take little space, the one place for it: the smallest first,
 * but of those of about its size ([SIMILAR_SIZE]) the better one, mostly the one with the more efficient codec. So AV1 wins
 * against HEVC of the same size, but not with 20 GB against 2 GB. The queue, the smaller versions and the duplicate cleanup rank by it.
 */
object SmallestFirst {
    /** Versions which are at most this much larger than the smallest one compete with it. */
    const val SIMILAR_SIZE = 0.10

    /** The [versions] by their [size], of about the same size first the [better] one, then the smaller one. Else they keep their order. */
    fun <T> rank(versions: List<T>, size: (T) -> Double, better: Comparator<T>): List<T> {
        val order = better.thenBy(size)
        val left = versions.toMutableList()
        // one by one: "about the same size" isn't transitive, a comparator can't tell it
        return List(versions.size) {
            val limit = left.minOf(size) * (1 + SIMILAR_SIZE)
            left.filter { size(it) <= limit }.minWith(order).also { left.remove(it) }
        }
    }

    /** [rank] with the more efficient codec as the better one, [codec] is its `codec_name` of ffprobe. */
    fun <T> rankByCodec(versions: List<T>, size: (T) -> Double, codec: (T) -> String?): List<T> =
        rank(versions, size, compareBy { VideoBitrates.efficiency(codec(it)) })

    /** The [versions] sorted by [groups], those which are equal by it together, to rank each group on its own. */
    fun <T> grouped(versions: List<T>, groups: Comparator<T>): List<List<T>> =
        versions.sortedWith(groups).fold(mutableListOf<MutableList<T>>()) { found, version ->
            if (found.isNotEmpty() && groups.compare(found.last().last(), version) == 0) found.last() += version else found += mutableListOf(version)
            found
        }
}
