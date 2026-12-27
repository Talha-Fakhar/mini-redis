package miniredis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class SearchIndexTest {
    private final SearchIndex index = new SearchIndex();

    private List<String> ids(String query) {
        return index.search(query, 10).stream().map(SearchIndex.Result::id).toList();
    }

    @Test
    void ranksRareWordsRepeatsAndShortDocumentsHigher() {
        index.add("long", "java and a very long story about many other unrelated things");
        index.add("short", "java story");
        index.add("rare", "java selector");
        index.add("none", "python");
        // "story" is in two documents; the short one wins. "rare" only shares the common word.
        assertEquals(List.of("short", "long", "rare"), ids("java story"));
        assertEquals("rare", ids("java selector").get(0));
        assertEquals(List.of(), ids("the and of"));
        assertEquals(List.of(), ids("missing"));
    }

    @Test
    void computesTheKnownBm25Score() {
        index.add("1", "red red blue");
        index.add("2", "blue");
        // rarity = ln(1 + (2 - 1 + 0.5) / (1 + 0.5)) = ln 2; average length = 2
        double expected = Math.log(2) * 2 * 2.2 / (2 + 1.2 * (0.25 + 0.75 * 3 / 2));
        assertEquals(expected, index.search("RED", 10).get(0).score(), 1e-12);
    }

    @Test
    void replacingAndRemovingLeavesNothingBehind() {
        assertTrue(index.add("1", "old words"));
        assertEquals(false, index.add("1", "new words"));
        assertEquals(List.of(), ids("old"));
        assertEquals(List.of("1"), ids("new"));
        assertTrue(index.remove("1"));
        assertEquals(List.of(), ids("words"));
        assertEquals(0, index.size());
    }

    @Test
    void limitKeepsTheBestResultsAndHandlesAccents() {
        for (int i = 0; i < 50; i++) {
            index.add("d" + i, "word " + "filler ".repeat(i));
        }
        assertEquals(List.of("d0", "d1", "d2"),
                index.search("word", 3).stream().map(SearchIndex.Result::id).toList());
        index.add("fr", new String("Élève à Toulouse".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1));
        assertEquals(List.of("fr"),
                ids(new String("élève".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)));
    }
}
