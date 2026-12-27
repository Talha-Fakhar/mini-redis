package miniredis;

/** Pattern matching for KEYS: {@code *}, {@code ?}, {@code [abc]}, {@code [a-z]}, {@code [^a]} and {@code \} to escape. */
final class Glob {
    private Glob() {}

    /**
     * Remembers only the last star. When a later character does not fit, that star swallows one more
     * character and matching continues from there, so a pattern with many stars can't explode.
     */
    static boolean matches(String pattern, String text) {
        int p = 0;
        int t = 0;
        int star = -1;
        int starText = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                starText = t;
                continue;
            }
            int next = p < pattern.length() ? matchOne(pattern, p, text.charAt(t)) : -1;
            if (next >= 0) {
                p = next;
                t++;
            } else if (star >= 0) {
                p = star + 1;
                t = ++starText;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }

    /** Matches one character. Returns the pattern position after it, or -1. */
    private static int matchOne(String pattern, int p, char c) {
        char want = pattern.charAt(p);
        if (want == '?') {
            return p + 1;
        }
        if (want == '[') {
            return matchClass(pattern, p + 1, c);
        }
        if (want == '\\' && p + 1 < pattern.length()) {
            p++;
            want = pattern.charAt(p);
        }
        return want == c ? p + 1 : -1;
    }

    private static int matchClass(String pattern, int p, char c) {
        boolean negated = p < pattern.length() && pattern.charAt(p) == '^';
        if (negated) {
            p++;
        }
        boolean found = false;
        while (p < pattern.length() && pattern.charAt(p) != ']') {
            if (pattern.charAt(p) == '\\' && p + 1 < pattern.length()) {
                p++;
            }
            char low = pattern.charAt(p);
            char high = low;
            if (p + 2 < pattern.length() && pattern.charAt(p + 1) == '-' && pattern.charAt(p + 2) != ']') {
                high = pattern.charAt(p + 2);
                p += 2;
            }
            found |= Math.min(low, high) <= c && c <= Math.max(low, high);
            p++;
        }
        return found != negated ? Math.min(p + 1, pattern.length()) : -1;
    }
}
