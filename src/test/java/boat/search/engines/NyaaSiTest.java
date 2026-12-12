package boat.search.engines;

import boat.core.HttpHelper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class NyaaSiTest {

    @Tag("live")
    @Test
    public void shouldFindTorrents() {
        // Given
        // When
        // Then
        assertDoesNotThrow(() -> new NyaaSi(new HttpHelper()).searchTorrents("planet"));
    }
}