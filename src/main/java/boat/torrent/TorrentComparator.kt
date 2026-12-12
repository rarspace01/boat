package boat.torrent

class TorrentComparator {
    companion object : Comparator<SearchHit> {
        /** Releases above this size (40 GB) are huge remuxes, they only come first when nothing else is better. */
        const val HUGE_SIZE_IN_MB = 40.0 * 1024

        override fun compare(o1: SearchHit, o2: SearchHit): Int {
            return if (o1.searchRating > o2.searchRating) {
                -1
            } else if (o1.searchRating < o2.searchRating) {
                1
            } else {
                // with the same rating a huge release goes behind the others, then the bigger one first
                val isHuge1 = o1.sizeInMB > HUGE_SIZE_IN_MB
                val isHuge2 = o2.sizeInMB > HUGE_SIZE_IN_MB
                if (isHuge1 != isHuge2) isHuge1.compareTo(isHuge2) else o2.sizeInMB.compareTo(o1.sizeInMB)
            }
        }
    }
}
