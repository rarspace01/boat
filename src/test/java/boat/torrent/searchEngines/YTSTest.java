package boat.torrent.searchEngines;

import boat.config.BoatSettings;
import boat.torrent.SearchHit;
import boat.utilities.HttpHelper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class YTSTest {

    @Tag("live")
    @Test
    void shouldFindTorrents() {
        // Given
        // When
        assertDoesNotThrow(() -> new YTS(new HttpHelper(), new BoatSettings()).searchTorrents("planet"));
        // Then
    }

    @Tag("live")
    @Test
    void shouldFindTorrentsWithURL() {
        // Given
        // When
        List<SearchHit> torrentList = new YTS(new HttpHelper(), new BoatSettings()).searchTorrents("ThisshouldntbeafindableStringAtall");
        // Then
        assertEquals(0, torrentList.size());
    }
}