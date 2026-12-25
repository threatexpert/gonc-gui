package cn.threatexpert.gonc;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RemoteSelectionRulesTest {
    @Test
    public void matchesNestedSelectionsAndExclusionsByLongestRule() {
        Set<String> selected = new HashSet<>();
        Set<String> excluded = new HashSet<>();
        selected.add("photos");
        excluded.add("photos/raw");
        selected.add("photos/raw/keep.dng");

        assertTrue(RemoteSelectionRules.isSelected("photos/a.jpg", selected, excluded));
        assertFalse(RemoteSelectionRules.isSelected("photos/raw/skip.dng", selected, excluded));
        assertTrue(RemoteSelectionRules.isSelected("photos/raw/keep.dng", selected, excluded));
        assertFalse(RemoteSelectionRules.isSelected("photos2/a.jpg", selected, excluded));
        assertTrue(RemoteSelectionRules.hasSelectedParent("photos/a.jpg", selected));
        assertFalse(RemoteSelectionRules.hasSelectedParent("photos2/a.jpg", selected));
    }

    @Test
    public void rootSelectionCoversAllPathsUnlessExcluded() {
        Set<String> selected = new HashSet<>();
        Set<String> excluded = new HashSet<>();
        selected.add("");
        excluded.add("secret");

        assertTrue(RemoteSelectionRules.isSelected("readme.txt", selected, excluded));
        assertTrue(RemoteSelectionRules.isSelected("docs/a.pdf", selected, excluded));
        assertFalse(RemoteSelectionRules.isSelected("secret", selected, excluded));
        assertFalse(RemoteSelectionRules.isSelected("secret/key.txt", selected, excluded));
        assertTrue(RemoteSelectionRules.hasSelectedParent("readme.txt", selected));
    }

    @Test
    public void evaluatesFiveThousandSelectedPathsQuickly() {
        Set<String> selected = new HashSet<>();
        Set<String> excluded = new HashSet<>();
        String[] paths = new String[5000];
        for (int i = 0; i < paths.length; i++) {
            String path = "camera/IMG_" + i + ".jpg";
            paths[i] = path;
            selected.add(path);
        }

        long startNs = System.nanoTime();
        int count = 0;
        for (String path : paths) {
            if (RemoteSelectionRules.isSelected(path, selected, excluded)) {
                count++;
            }
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertEquals(5000, count);
        assertTrue("Expected O(depth) selection check to finish quickly, took " + elapsedMs + "ms", elapsedMs < 500L);
    }
}
