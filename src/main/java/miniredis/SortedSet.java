package miniredis;

import java.util.HashMap;
import java.util.Map;

/** A hash map for "what is this member's score?" and a skip list for everything about order. */
final class SortedSet {
    private final Map<String, Double> scores = new HashMap<>();
    private final SkipList order = new SkipList();

    /** Returns true if the member is new. */
    boolean set(String member, double score) {
        double normal = score + 0.0; // turns -0.0 into 0.0
        Double old = scores.put(member, normal);
        if (old != null) {
            if (old == normal) {
                return false;
            }
            order.remove(member, old);
        }
        order.insert(member, normal);
        return old == null;
    }

    boolean remove(String member) {
        Double score = scores.remove(member);
        return score != null && order.remove(member, score);
    }

    Double score(String member) {
        return scores.get(member);
    }

    Integer rank(String member) {
        Double score = scores.get(member);
        return score == null ? null : order.rank(member, score);
    }

    int size() {
        return order.size();
    }

    SkipList.Node at(int index) {
        return order.at(index);
    }

    SkipList.Node firstFrom(double min, boolean exclusive) {
        return order.firstFrom(min, exclusive);
    }
}
