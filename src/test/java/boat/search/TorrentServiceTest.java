package boat.search;

import java.util.List;

import boat.core.HttpHelper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class TorrentServiceTest {

    @Tag("live")
    @Test
    void getTrackerUrls() {
        // Given
        TorrentService torrentService = new TorrentService(new HttpHelper());
        // When
        List<String> trackerUrls = torrentService.getTrackerUrls();
        // Then
        assertTrue(trackerUrls.size()>0);
    }
}