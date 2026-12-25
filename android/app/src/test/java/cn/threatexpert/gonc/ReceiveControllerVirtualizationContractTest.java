package cn.threatexpert.gonc;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ReceiveControllerVirtualizationContractTest {
    @Test
    public void remoteFileListUsesVirtualizedListViewAdapter() throws Exception {
        String source = source("ReceiveController.java");
        assertTrue(source.contains("new InterceptingListView(context())"));
        assertTrue(source.contains("new RemoteFilesAdapter(visible, showParent)"));
        assertTrue(source.contains("RemoteSelectionRules.isSelected"));
        assertFalse("Must not eagerly inflate every remote file row into a ScrollView LinearLayout",
                source.contains("list.addView(remoteFileRow("));
    }

    @Test
    public void savedListPositionIgnoresTheCallbackBeforeLayout() throws Exception {
        String source = source("ReceiveController.java");
        int start = source.indexOf("public void onScroll(AbsListView view");
        int guard = source.indexOf("if (visibleItemCount == 0)", start);
        int save = source.indexOf("savedListFirstVisiblePosition = firstVisibleItem", start);
        assertTrue(start >= 0 && guard > start && save > guard);
    }

    @Test
    public void rowControlsStayReachableByKeyboard() throws Exception {
        String source = source("ReceiveController.java");
        assertTrue(source.contains("listView.setItemsCanFocus(true)"));
        assertFalse(source.contains("checkBox.setFocusable(false)"));
        assertFalse(source.contains("more.setFocusable(false)"));
        assertTrue(source.contains("labels.setFocusable(true)"));
        assertTrue(source.contains("checkBox.setContentDescription(displayName)"));
    }

    @Test
    public void onlyFolderRowsAreClickableAsAWhole() throws Exception {
        String source = source("ReceiveController.java");
        int bind = source.indexOf("void bind(HttpReceiver.RemoteFile file)");
        assertTrue(bind >= 0);
        assertTrue("Rows are reused, so this must be set on every bind",
                source.indexOf("root.setClickable(file.isDir)", bind) > bind
                        && source.indexOf("root.setFocusable(file.isDir)", bind) > bind);
    }

    @Test
    public void savedListPositionIsRestoredEvenWithinTheFirstRow() throws Exception {
        String source = source("ReceiveController.java");
        assertTrue(source.contains("if (currentNormalized.equals(savedListScrollPath)) {"));
    }

    @Test
    public void singleFileLookupChecksTheSavedUriBeforeListingTheFolder() throws Exception {
        String source = source("HttpReceiver.java");
        int start = source.indexOf("DocumentInfo findExisting(");
        int single = source.indexOf("if (!batch)", start);
        int listing = source.indexOf("dirFiles = treeChildren(parent)", start);
        assertTrue(start >= 0 && single > start && listing > single);
        assertTrue(source.contains("boolean batch = files.size() > 1;"));
    }

    private static String source(String name) throws Exception {
        return new String(
                Files.readAllBytes(Paths.get("src/main/java/cn/threatexpert/gonc", name)),
                StandardCharsets.UTF_8);
    }
}
