package boat.torrent;

import java.util.List;

public interface TorrentSearchEngine {

    List<SearchHit> searchTorrents(String torrentName);

    /**
     * Like {@link #searchTorrents(String)}, for engines which can also search by the IMDb id (like "tt0123456") of the
     * wanted movie or series.
     */
    default List<SearchHit> searchTorrents(String torrentName, String imdbId) {
        return searchTorrents(torrentName);
    }

    /** Whether the engine answers at the moment. */
    default boolean isAvailable() {
        return !searchTorrents("blue").isEmpty();
    }

    String getBaseUrl();

}