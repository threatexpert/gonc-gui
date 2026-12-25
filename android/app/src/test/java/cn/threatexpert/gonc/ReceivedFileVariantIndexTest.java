package cn.threatexpert.gonc;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ReceivedFileVariantIndexTest {
    @Test
    public void matchesExactSameCandidatesAsLinearVariantScan() {
        List<String> localNames = Arrays.asList(
                "a.apk",
                "a (1).apk",
                "a(2).apk",
                "a-3.apk",
                "a_4.apk",
                "a 5.apk",
                "a6.apk",
                "a (1) .apk",
                "a.txt",
                "archive.tar.gz",
                "archive.tar (1).gz",
                "README",
                "README (1)",
                "README-2",
                "README.txt",
                ".nomedia",
                ".nomedia (1)",
                "long_0000000000000000000000000001.jpg",
                "IMG_0001.jpg",
                "IMG_0001 (1).jpg",
                "IMG_0002.jpg"
        );
        ReceivedFileVariantIndex<String> index = new ReceivedFileVariantIndex<>();
        for (String name : localNames) {
            index.put(name, name);
        }

        List<String> queries = Arrays.asList(
                "a.apk",
                "archive.tar.gz",
                "README",
                ".nomedia",
                "long.jpg",
                "IMG_0001.jpg",
                "IMG_0002.jpg",
                "missing.bin"
        );
        for (String query : queries) {
            Set<String> expected = new HashSet<>();
            for (String local : localNames) {
                if (HttpReceiver.isNameVariant(local, query)) {
                    expected.add(local);
                }
            }
            Set<String> actual = new HashSet<>(index.variantsOf(query));
            assertEquals("Mismatch for query " + query, expected, actual);
        }

        index.remove("a (1).apk");
        assertFalse(index.variantsOf("a.apk").contains("a (1).apk"));
        assertTrue(index.variantsOf("a.apk").contains("a.apk"));
    }

    @Test
    public void matchesFiveThousandCameraFilesQuickly() {
        ReceivedFileVariantIndex<String> index = new ReceivedFileVariantIndex<>();
        List<String> remoteNames = new ArrayList<>(5000);
        for (int i = 0; i < 5000; i++) {
            String name = String.format("IMG_%04d.jpg", i);
            remoteNames.add(name);
            index.put(name, name);
            if (i % 100 == 0) {
                String copy = String.format("IMG_%04d (1).jpg", i);
                index.put(copy, copy);
            }
        }

        long startNs = System.nanoTime();
        int matched = 0;
        for (String name : remoteNames) {
            List<String> variants = index.variantsOf(name);
            if (!variants.isEmpty()) {
                matched++;
            }
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        assertEquals(5000, matched);
        assertEquals(2, index.variantsOf("IMG_0000.jpg").size());
        assertEquals(1, index.variantsOf("IMG_0001.jpg").size());
        assertTrue("Expected indexed variant lookup to finish quickly, took " + elapsedMs + "ms", elapsedMs < 500L);
    }
}
