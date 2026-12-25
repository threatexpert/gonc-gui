package cn.threatexpert.gonc;

import java.util.Set;

/**
 * O(depth) path-selection rule matching for remote file trees.
 *
 * <p>Callers store normalized paths in {@code selectedNormalized} and
 * {@code excludedNormalized}. Matching walks from a path up through its
 * ancestors using O(1) set lookups rather than scanning the entire rule set.
 */
final class RemoteSelectionRules {
    private RemoteSelectionRules() {
    }

    static String normalizePath(String path) {
        String clean = path == null ? "" : path.trim().replace('\\', '/');
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        while (clean.endsWith("/") && clean.length() > 1) {
            clean = clean.substring(0, clean.length() - 1);
        }
        return ".".equals(clean) ? "" : clean;
    }

    static String parentPath(String path) {
        String normalized = normalizePath(path);
        int slash = normalized.lastIndexOf('/');
        return slash <= 0 ? "" : normalized.substring(0, slash);
    }

    static String baseName(String path) {
        String normalized = normalizePath(path);
        if (normalized.isEmpty()) {
            return "/";
        }
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    static int pathRuleRank(String normalizedPath) {
        if (normalizedPath == null || normalizedPath.isEmpty()) {
            return 0;
        }
        int rank = 1;
        for (int i = 0; i < normalizedPath.length(); i++) {
            if (normalizedPath.charAt(i) == '/') {
                rank++;
            }
        }
        return rank + 1;
    }

    static int longestPathRuleMatch(String path, Set<String> normalizedRules) {
        if (normalizedRules == null || normalizedRules.isEmpty()) {
            return -1;
        }
        String normalized = normalizePath(path);
        if (!normalized.isEmpty()) {
            String candidate = normalized;
            while (true) {
                if (normalizedRules.contains(candidate)) {
                    return pathRuleRank(candidate);
                }
                int slash = candidate.lastIndexOf('/');
                if (slash < 0) {
                    break;
                }
                candidate = candidate.substring(0, slash);
            }
        }
        return normalizedRules.contains("") ? 0 : -1;
    }

    static boolean isSelected(String path, Set<String> selectedNormalized, Set<String> excludedNormalized) {
        int selectedRank = longestPathRuleMatch(path, selectedNormalized);
        if (selectedRank < 0) {
            return false;
        }
        int excludedRank = longestPathRuleMatch(path, excludedNormalized);
        return excludedRank < 0 || selectedRank > excludedRank;
    }

    static boolean hasSelectedParent(String path, Set<String> selectedNormalized) {
        String normalized = normalizePath(path);
        String parent = parentPath(normalized);
        return !parent.equals(normalized) && longestPathRuleMatch(parent, selectedNormalized) >= 0;
    }
}
