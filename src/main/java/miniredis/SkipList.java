package miniredis;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Members ordered by score, then by name.
 *
 * <p>A skip list is a linked list with express lanes. Every node is in lane 0, about a quarter of them
 * are also in lane 1, a quarter of those in lane 2, and so on. A search starts in the top lane and drops
 * down when the next node is too far, so it takes O(log n) steps on average.
 *
 * <p>Each forward link also stores its span: how many lane-0 steps it jumps over. Adding up the spans on
 * the way gives a member's position, which makes ZRANK and ZRANGE O(log n) too.
 */
final class SkipList {
    private static final int MAX_LEVEL = 32;

    static final class Node {
        final String member;
        final double score;
        private final Node[] next;
        private final int[] span;

        private Node(String member, double score, int levels) {
            this.member = member;
            this.score = score;
            this.next = new Node[levels];
            this.span = new int[levels];
        }

        Node next() {
            return next[0];
        }

        private boolean isBefore(double otherScore, String otherMember) {
            int byScore = Double.compare(score, otherScore);
            return byScore < 0 || (byScore == 0 && member.compareTo(otherMember) < 0);
        }
    }

    private final Node head = new Node("", Double.NEGATIVE_INFINITY, MAX_LEVEL);
    private int levels = 1;
    private int size;

    int size() {
        return size;
    }

    /** The member must not be in the list already. */
    void insert(String member, double score) {
        Node[] before = new Node[MAX_LEVEL]; // last node before the new one, per lane
        int[] rank = new int[MAX_LEVEL]; // position of that node
        Node node = head;
        for (int i = levels - 1; i >= 0; i--) {
            rank[i] = i == levels - 1 ? 0 : rank[i + 1];
            while (node.next[i] != null && node.next[i].isBefore(score, member)) {
                rank[i] += node.span[i];
                node = node.next[i];
            }
            before[i] = node;
        }

        int height = randomLevel();
        for (int i = levels; i < height; i++) {
            before[i] = head;
            head.span[i] = size;
        }
        levels = Math.max(levels, height);

        Node added = new Node(member, score, height);
        for (int i = 0; i < height; i++) {
            added.next[i] = before[i].next[i];
            before[i].next[i] = added;
            int skipped = rank[0] - rank[i];
            added.span[i] = before[i].span[i] - skipped;
            before[i].span[i] = skipped + 1;
        }
        for (int i = height; i < levels; i++) {
            before[i].span[i]++; // higher lanes now jump over one more node
        }
        size++;
    }

    boolean remove(String member, double score) {
        Node[] before = new Node[MAX_LEVEL];
        Node node = head;
        for (int i = levels - 1; i >= 0; i--) {
            while (node.next[i] != null && node.next[i].isBefore(score, member)) {
                node = node.next[i];
            }
            before[i] = node;
        }
        Node target = node.next[0];
        if (target == null || target.score != score || !target.member.equals(member)) {
            return false;
        }
        for (int i = 0; i < levels; i++) {
            if (before[i].next[i] == target) {
                before[i].span[i] += target.span[i] - 1;
                before[i].next[i] = target.next[i];
            } else {
                before[i].span[i]--;
            }
        }
        while (levels > 1 && head.next[levels - 1] == null) {
            levels--;
        }
        size--;
        return true;
    }

    /** Zero-based position of a member that is in the list. */
    int rank(String member, double score) {
        int rank = 0;
        Node node = head;
        for (int i = levels - 1; i >= 0; i--) {
            while (node.next[i] != null && node.next[i].isBefore(score, member)) {
                rank += node.span[i];
                node = node.next[i];
            }
        }
        return rank;
    }

    /** The node at a zero-based position, or null. */
    Node at(int index) {
        int left = index + 1;
        Node node = head;
        for (int i = levels - 1; i >= 0; i--) {
            while (node.next[i] != null && node.span[i] <= left) {
                left -= node.span[i];
                node = node.next[i];
            }
            if (left == 0) {
                return node == head ? null : node;
            }
        }
        return null;
    }

    /** The first node with score >= min, or > min when exclusive. */
    Node firstFrom(double min, boolean exclusive) {
        Node node = head;
        for (int i = levels - 1; i >= 0; i--) {
            while (node.next[i] != null
                    && (exclusive ? node.next[i].score <= min : node.next[i].score < min)) {
                node = node.next[i];
            }
        }
        return node.next[0];
    }

    private static int randomLevel() {
        int level = 1;
        while (level < MAX_LEVEL && ThreadLocalRandom.current().nextInt(4) == 0) {
            level++;
        }
        return level;
    }
}
