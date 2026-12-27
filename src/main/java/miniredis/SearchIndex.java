package miniredis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * A small full-text search engine.
 *
 * <p>It keeps an inverted index: for each word, the documents that contain it and how often. A query
 * only looks at the documents that share a word with it, never at the whole collection.
 *
 * <p>Results are ranked with BM25. A document scores higher when it repeats a query word (with less
 * gain each time), when that word is rare in the collection, and when the document is short.
 */
final class SearchIndex {
    record Result(String id, double score) {}

    private static final double K1 = 1.2; // how fast repeating a word stops helping
    private static final double B = 0.75; // how much long documents are penalised
    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "in", "is", "it", "of", "on",
            "or", "that", "the", "this", "to", "was", "with");
    /** Best score first; equal scores are ordered by id so results never change between runs. */
    private static final Comparator<Result> BEST_FIRST =
            Comparator.comparingDouble(Result::score).reversed().thenComparing(Result::id);

    private final Map<String, Map<String, Integer>> postings = new HashMap<>();
    private final Map<String, Integer> lengths = new HashMap<>();
    private final Map<String, String> texts = new LinkedHashMap<>();
    private long totalLength;

    /** Adds a document, or replaces the one with the same id. Returns true if the id is new. */
    boolean add(String id, String text) {
        boolean isNew = !remove(id);
        List<String> words = tokenize(text);
        for (String word : words) {
            postings.computeIfAbsent(word, w -> new HashMap<>()).merge(id, 1, Integer::sum);
        }
        lengths.put(id, words.size());
        texts.put(id, text);
        totalLength += words.size();
        return isNew;
    }

    boolean remove(String id) {
        String text = texts.remove(id);
        if (text == null) {
            return false;
        }
        for (String word : new LinkedHashSet<>(tokenize(text))) {
            Map<String, Integer> documents = postings.get(word);
            documents.remove(id);
            if (documents.isEmpty()) {
                postings.remove(word);
            }
        }
        totalLength -= lengths.remove(id);
        return true;
    }

    List<Result> search(String query, int limit) {
        if (limit <= 0 || texts.isEmpty()) {
            return List.of();
        }
        double averageLength = Math.max(1.0, (double) totalLength / texts.size());
        Map<String, Double> scores = new HashMap<>();
        for (String word : new LinkedHashSet<>(tokenize(query))) {
            Map<String, Integer> documents = postings.getOrDefault(word, Map.of());
            double rarity = Math.log(1 + (texts.size() - documents.size() + 0.5) / (documents.size() + 0.5));
            documents.forEach((id, count) -> {
                double lengthPenalty = K1 * (1 - B + B * lengths.get(id) / averageLength);
                scores.merge(id, rarity * count * (K1 + 1) / (count + lengthPenalty), Double::sum);
            });
        }
        // The heap holds the best results so far with the worst on top, so n matches cost n log(limit).
        PriorityQueue<Result> best = new PriorityQueue<>(BEST_FIRST.reversed());
        scores.forEach((id, score) -> {
            best.add(new Result(id, score));
            if (best.size() > limit) {
                best.poll();
            }
        });
        List<Result> results = new ArrayList<>(best);
        Collections.sort(results, BEST_FIRST);
        return results;
    }

    int size() {
        return texts.size();
    }

    Map<String, String> documents() {
        return Collections.unmodifiableMap(texts);
    }

    /** Lower-cases the text and splits it into words. Values are raw bytes, so decode UTF-8 first. */
    static List<String> tokenize(String raw) {
        String text = new String(raw.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
        List<String> words = new ArrayList<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{M}\\p{N}]+")) {
            if (!word.isEmpty() && !STOP_WORDS.contains(word)) {
                words.add(word);
            }
        }
        return words;
    }
}
