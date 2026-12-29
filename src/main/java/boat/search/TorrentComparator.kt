package boat.search

class TorrentComparator {
    companion object : Comparator<SearchHit> {
        override fun compare(o1: SearchHit, o2: SearchHit): Int {
            return if (o1.searchRating > o2.searchRating) {
                -1
            } else if (o1.searchRating < o2.searchRating) {
                1
            } else {
                // too large ones are rated down already
                o2.sizeInMB.compareTo(o1.sizeInMB)
            }
        }
    }
}
