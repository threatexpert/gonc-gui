package cn.threatexpert.gonc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * O(1) amortized lookup index for {@link HttpReceiver#isNameVariant(String, String)}.
 *
 * <p>Indexing every local filename by its exact name plus the base names that
 * can be derived by stripping a single trailing collision suffix avoids
 * scanning an entire directory (O(N^2)) when matching thousands of remote files.
 */
final class ReceivedFileVariantIndex<T> {
    private static final int MAX_SUFFIX_POSITIONS = 24;

    private final Map<String, T> byName = new LinkedHashMap<>();
    private final Map<String, List<String>> buckets = new HashMap<>();
    private final List<String> fallbackCandidates = new ArrayList<>();

    void put(String name, T value) {
        if (name == null) {
            return;
        }
        boolean existed = byName.containsKey(name);
        byName.put(name, value);
        if (!existed) {
            indexName(name);
        }
    }

    T get(String name) {
        return name == null ? null : byName.get(name);
    }

    boolean containsKey(String name) {
        return name != null && byName.containsKey(name);
    }

    T remove(String name) {
        return name == null ? null : byName.remove(name);
    }

    List<T> variantsOf(String baseName) {
        List<T> result = new ArrayList<>();
        if (baseName == null || byName.isEmpty()) {
            return result;
        }
        Set<String> seen = null;
        List<String> bucket = buckets.get(baseName);
        if (bucket != null) {
            for (String candidate : bucket) {
                T value = byName.get(candidate);
                if (value == null || !HttpReceiver.isNameVariant(candidate, baseName)) {
                    continue;
                }
                if (seen == null) {
                    seen = new HashSet<>();
                }
                if (seen.add(candidate)) {
                    result.add(value);
                }
            }
        }
        if (!fallbackCandidates.isEmpty()) {
            for (String candidate : fallbackCandidates) {
                T value = byName.get(candidate);
                if (value == null || !HttpReceiver.isNameVariant(candidate, baseName)) {
                    continue;
                }
                if (seen == null) {
                    seen = new HashSet<>();
                }
                if (seen.add(candidate)) {
                    result.add(value);
                }
            }
        }
        return result;
    }

    private void indexName(String candidate) {
        addToBucket(candidate, candidate);

        int dot = candidate.lastIndexOf('.');
        String candStem;
        String ext;
        if (dot > 0) {
            candStem = candidate.substring(0, dot);
            ext = candidate.substring(dot);
        } else if (dot == 0) {
            // Hidden file without another dot: isNameVariant only accepts exact match.
            return;
        } else {
            candStem = candidate;
            ext = "";
        }

        int trimmedEnd = candStem.length();
        while (trimmedEnd > 0 && candStem.charAt(trimmedEnd - 1) <= ' ') {
            trimmedEnd--;
        }
        if (trimmedEnd <= 0) {
            return;
        }

        if (candStem.charAt(trimmedEnd - 1) == ')') {
            int open = candStem.lastIndexOf('(', trimmedEnd - 1);
            if (open > 0 && isTrimmedDigits(candStem, open + 1, trimmedEnd - 1)) {
                int cut = open;
                while (cut > 0 && candStem.charAt(cut - 1) <= ' ') {
                    cut--;
                }
                if (open - cut > MAX_SUFFIX_POSITIONS) {
                    fallbackCandidates.add(candidate);
                    return;
                }
                for (int k = cut; k <= open; k++) {
                    if (k > 0) {
                        addToBucket(candStem.substring(0, k) + ext, candidate);
                    }
                }
            }
            return;
        }

        if (Character.isDigit(candStem.charAt(trimmedEnd - 1))) {
            int digitStart = trimmedEnd;
            while (digitStart > 0 && Character.isDigit(candStem.charAt(digitStart - 1))) {
                digitStart--;
            }
            int sepStart = digitStart;
            while (sepStart > 0) {
                char c = candStem.charAt(sepStart - 1);
                if (c == '-' || c == '_' || c <= ' ') {
                    sepStart--;
                } else {
                    break;
                }
            }
            if (trimmedEnd - sepStart > MAX_SUFFIX_POSITIONS) {
                fallbackCandidates.add(candidate);
                return;
            }
            for (int k = sepStart; k < trimmedEnd; k++) {
                if (k > 0) {
                    addToBucket(candStem.substring(0, k) + ext, candidate);
                }
            }
        }
    }

    private void addToBucket(String key, String candidate) {
        List<String> list = buckets.get(key);
        if (list == null) {
            list = new ArrayList<>(2);
            buckets.put(key, list);
        }
        list.add(candidate);
    }

    private static boolean isTrimmedDigits(String value, int start, int end) {
        int left = start;
        int right = end;
        while (left < right && value.charAt(left) <= ' ') {
            left++;
        }
        while (right > left && value.charAt(right - 1) <= ' ') {
            right--;
        }
        if (left >= right) {
            return false;
        }
        for (int i = left; i < right; i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
