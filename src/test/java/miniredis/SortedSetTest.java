package miniredis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class SortedSetTest {
    /** Makes thousands of random changes and compares every answer with a simple sorted list. */
    @Test
    void behavesLikeASortedList() {
        Random random = new Random(42);
        SortedSet set = new SortedSet();
        Map<String, Double> model = new TreeMap<>();
        for (int step = 0; step < 20_000; step++) {
            String member = "m" + random.nextInt(300);
            if (random.nextInt(3) == 0) {
                assertEquals(model.remove(member) != null, set.remove(member));
            } else {
                double score = random.nextInt(50) - 25; // few scores, so ties are common
                assertEquals(model.put(member, score) == null, set.set(member, score));
            }
            if (step % 200 == 0) {
                check(model, set);
            }
        }
        for (String member : List.copyOf(model.keySet())) {
            set.remove(member);
        }
        assertEquals(0, set.size());
        assertNull(set.at(0));
    }

    private static void check(Map<String, Double> model, SortedSet set) {
        List<Map.Entry<String, Double>> sorted = new ArrayList<>(model.entrySet());
        sorted.sort(Map.Entry.<String, Double>comparingByValue().thenComparing(Comparator.comparing(Map.Entry::getKey)));
        assertEquals(sorted.size(), set.size());
        for (int i = 0; i < sorted.size(); i++) {
            assertEquals(sorted.get(i).getKey(), set.at(i).member);
            assertEquals(i, set.rank(sorted.get(i).getKey()));
        }
        assertNull(set.at(sorted.size()));
        for (double score = -26; score <= 26; score++) {
            double min = score;
            String from = sorted.stream().filter(e -> e.getValue() >= min).map(Map.Entry::getKey).findFirst().orElse(null);
            String after = sorted.stream().filter(e -> e.getValue() > min).map(Map.Entry::getKey).findFirst().orElse(null);
            assertEquals(from, name(set.firstFrom(score, false)));
            assertEquals(after, name(set.firstFrom(score, true)));
        }
    }

    private static String name(SkipList.Node node) {
        return node == null ? null : node.member;
    }
}
