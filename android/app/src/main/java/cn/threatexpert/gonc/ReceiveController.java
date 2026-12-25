package cn.threatexpert.gonc;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Receive ("receive files") module: the largest and most intricate screen. Owns
 * the P2P receive session, the remote file-browser state, and the multi-worker
 * download pipeline. The host keeps the save-location picker (Activity-coupled
 * SAF), feeds the chosen folder in via {@link #setSaveLocation}, and renders the
 * shared activity/metrics chrome by pulling {@link #metrics()}/{@link #endpoint()}.
 */
final class ReceiveController {
    private static final DateTimeFormatter TIMESTAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private ModuleHost host;
    private final TransferMetrics receiveMetrics = new TransferMetrics(true);
    private final ReceiveReportState receiveReportState = new ReceiveReportState();
    private final Object downloadProgressLock = new Object();

    private boolean receiveUseUdp;
    private boolean receiveQrRetired;
    private boolean receivePasswordVisible;
    private int receivePasswordVisibilityToken;
    private String receivePassword = "";
    private Uri saveTreeUri;
    private String saveLocationLabel;
    private NearbyController nearby;
    /** The Nearby transfer being downloaded, or null for a passphrase session. */
    private String nearbyTransferId;
    private String nearbyPeerName = "";
    /** Run whose first file list starts downloading everything, for Nearby. */
    private long nearbyAutoDownloadRun;
    private String receiveEndpoint = "";
    private String remoteListStatus = "Idle";
    private String remoteCurrentPath = "";
    private boolean remoteCurrentPathMissing;
    private final List<HttpReceiver.RemoteFile> remoteFiles = new ArrayList<>();
    private final Map<String, HttpReceiver.ReceivedTarget> receivedTargets = new LinkedHashMap<>();
    private long receivedTargetCheckId;
    private final ReceivedCompletionRefresh completionRefresh = new ReceivedCompletionRefresh();
    private boolean shutdown;
    private final Set<String> selectedRemotePaths = new HashSet<>();
    private final Set<String> excludedRemotePaths = new HashSet<>();
    private int remoteFileCount;
    private int remoteDirCount;
    private long remoteTotalBytes;
    private boolean resumeDownloads = true;
    private String downloadStatus = "Idle";
    private int downloadDoneFiles;
    private int downloadTotalFiles;
    private long downloadDoneBytes;
    private long downloadTotalBytes;
    private long downloadNetworkBytes;
    private double downloadBytesPerSecond;
    private int downloadSkippedFiles;
    private int downloadResumedFiles;
    private int downloadFailedFiles;
    private long downloadStartedAtMs;
    private long downloadFinishedAtMs;
    private String receiveStatus = "Idle";
    private GoncBridge.Session receiveSession;
    private HttpReceiver.Session remoteListSession;
    private HttpReceiver.Session receiveDownload;
    private long receiveDownloadId;
    private long receiveRunId;
    private long lastDownloadProgressRenderMs;
    private boolean downloadProgressRenderPending;
    private boolean downloadProgressApplyPending;
    private DownloadProgressSnapshot pendingDownloadProgress;
    private TextView downloadStatusView;
    private TextView downloadDetailView;
    private ProgressBar downloadProgressBar;
    private TextView downloadSummaryView;
    private View receiveConnectionDotView;
    private TextView receiveConnectionLabelView;
    private TextView remoteFilesSummaryTextView;
    private TextView remoteFilesTotalSummaryTextView;
    private Button downloadSelectedButton;
    private Button connectButton;
    private Button scanConnectButton;
    private RemoteFilesAdapter remoteFilesAdapter;
    private long remoteFilesRevision;
    private long cachedVisibleRevision = -1L;
    private String cachedVisiblePath;
    private List<HttpReceiver.RemoteFile> cachedVisibleRemoteFiles = Collections.emptyList();
    private String savedListScrollPath;
    private int savedListFirstVisiblePosition;
    private int savedListTopOffset;

    ReceiveController(ModuleHost host) {
        this.host = host;
        saveLocationLabel = string(R.string.default_save_location);
    }

    /** Rebind to the current host after an Activity recreation (config change). */
    void attach(ModuleHost host) {
        this.host = host;
    }

    // --- exposed state for the host's shared chrome -----------------------

    TransferMetrics metrics() {
        return receiveMetrics;
    }

    String status() {
        return receiveStatus;
    }

    String endpoint() {
        return receiveEndpoint;
    }

    boolean isRunning() {
        return receiveSession != null;
    }

    /** True when any receive worker (session, remote listing, or download) is live. */
    boolean isBusy() {
        return receiveSession != null || remoteListSession != null || receiveDownload != null
                || completionRefresh.isPending();
    }

    void attachNearby(NearbyController nearby) {
        this.nearby = nearby;
    }

    String saveLocationLabel() {
        return saveLocationLabel == null ? "" : saveLocationLabel;
    }

    /** Whether an accepted Nearby transfer could start downloading now. */
    boolean canAcceptNearby() {
        return canStartReceiveConnection();
    }

    /**
     * Starts downloading an accepted Nearby transfer from the sender's share
     * at {@code endpoint}, exactly like a connected passphrase session, and
     * downloads every file. Returns false when a receive is already running.
     */
    boolean beginNearbyReceive(String transferId, String peerName, String endpoint) {
        if (!canStartReceiveConnection() || endpoint == null || !endpoint.startsWith("http://")) {
            return false;
        }
        resetForNewRun();
        receiveStatus = "Ready";
        long runId = ++receiveRunId;
        nearbyTransferId = transferId;
        nearbyPeerName = peerName == null ? "" : peerName;
        nearbyAutoDownloadRun = runId;
        receiveSession = new NearbyReceiveSession(transferId);
        receiveDownloadId++;
        receivedTargets.clear();
        receivedTargetCheckId++;
        completionRefresh.cancel();
        receiveMetrics.p2pStatus = "connected";
        receiveQrRetired = true;
        host.log("info", "Nearby: receiving from " + nearbyPeerName);
        loadRemoteFiles(endpoint, runId);
        host.refreshForegroundService();
        host.requestRender();
        return true;
    }

    /** The Nearby side ended the transfer (for example the sender cancelled). */
    void onNearbyReceiveEnded(String transferId) {
        if (transferId == null || !transferId.equals(nearbyTransferId)) {
            return;
        }
        nearbyTransferId = null;
        nearbyAutoDownloadRun = 0;
        if (remoteListSession != null) {
            remoteListSession.stop();
            remoteListSession = null;
        }
        if (receiveDownload != null) {
            receiveDownload.stop();
        }
        endNearbySession();
        host.refreshForegroundService();
        host.requestRender();
    }

    private void endNearbySession() {
        receiveSession = null;
        receiveStatus = "Idle";
        receiveMetrics.markStopped();
    }

    /** Reports a Nearby download that could not start or finish. */
    private void failNearby(String reason) {
        String id = nearbyTransferId;
        if (id == null) {
            return;
        }
        nearbyTransferId = null;
        nearbyAutoDownloadRun = 0;
        endNearbySession();
        if (nearby != null) {
            nearby.finishReceive(id, false, reason);
        }
        host.refreshForegroundService();
        host.requestRender();
    }

    private void startNearbyDownload() {
        if (remoteFiles.isEmpty()) {
            failNearby("no files were shared");
            return;
        }
        refreshAndStartDownload(Collections.singletonList(""), false);
        if (receiveDownload == null && remoteListSession == null) {
            failNearby("the files could not be saved on this device");
        }
    }

    /** Stopping a Nearby receive cancels the transfer on both devices. */
    private final class NearbyReceiveSession implements GoncBridge.Session {
        private final String transferId;

        NearbyReceiveSession(String transferId) {
            this.transferId = transferId;
        }

        @Override
        public void stop() {
            if (nearby != null) {
                nearby.cancel(transferId);
            }
        }

        @Override
        public void updateShareItems(java.util.List<ShareItem> items) {
        }
    }

    boolean isDownloading() {
        return receiveDownload != null || completionRefresh.isPending();
    }

    /**
     * Foreground-service contribution: null when no receive worker is live. The
     * dot mirrors the in-app connection chip (red/green/yellow); progress is a
     * 0..100 bar while downloading with a known total, otherwise -1 (so the
     * notification just shows the connection status).
     */
    GoncForegroundService.State foregroundState() {
        if (!isBusy()) {
            return null;
        }
        GoncForegroundService.Dot dot =
                GoncForegroundService.dotForState(host.ui().connectionState(receiveMetrics));
        int progress = -1;
        if (receiveDownload != null && downloadTotalBytes > 0) {
            long pct = downloadDoneBytes * 100 / downloadTotalBytes;
            progress = (int) Math.max(0, Math.min(100, pct));
        }
        return new GoncForegroundService.State(dot, progress);
    }

    double currentDownloadSpeed() {
        return receiveDownload == null ? 0 : downloadBytesPerSecond;
    }

    /** Whether the secondary remote-files card should be shown next to the connect card. */
    boolean shouldShowRemoteFilesPanel() {
        return !receiveEndpoint.trim().isEmpty() || !remoteFiles.isEmpty() || !"Idle".equals(remoteListStatus);
    }

    void setSaveLocation(Uri uri, String label) {
        if (!ReceivedFileActionState.canStartNewConnection(
                receiveDownload != null, completionRefresh.isPending())) {
            return;
        }
        saveTreeUri = uri;
        saveLocationLabel = label;
    }

    // --- lifecycle --------------------------------------------------------

    /** Stop every receive worker quietly (no UI/log), e.g. on Activity destroy. */
    void shutdown() {
        shutdown = true;
        completionRefresh.cancel();
        PassphraseQrView.clearCache();
        receivedTargetCheckId++;
        GoncBridge.Session receive = receiveSession;
        HttpReceiver.Session list = remoteListSession;
        HttpReceiver.Session download = receiveDownload;
        receiveSession = null;
        remoteListSession = null;
        receiveDownload = null;
        receiveDownloadId++;
        if (receive != null) {
            receive.stop();
        }
        if (list != null) {
            list.stop();
        }
        if (download != null) {
            download.stop();
        }
    }

    /** Invalidate the running run and stop everything, e.g. when ending all tasks. */
    void endTask() {
        receiveRunId++;
        shutdown();
    }

    /** Reset transient state for a fresh launch. */
    void resetForFreshLaunch() {
        completionRefresh.cancel();
        PassphraseQrView.clearCache();
        receiveUseUdp = false;
        receivePassword = "";
        receivePasswordVisible = false;
        receivePasswordVisibilityToken++;
        saveTreeUri = null;
        saveLocationLabel = string(R.string.default_save_location);
        receiveEndpoint = "";
        remoteListStatus = "Idle";
        remoteCurrentPath = "";
        remoteCurrentPathMissing = false;
        remoteFiles.clear();
        invalidateRemoteFilesCache(true);
        selectedRemotePaths.clear();
        excludedRemotePaths.clear();
        remoteFileCount = 0;
        remoteDirCount = 0;
        remoteTotalBytes = 0;
        resumeDownloads = true;
        downloadStatus = "Idle";
        downloadDoneFiles = 0;
        downloadTotalFiles = 0;
        downloadDoneBytes = 0;
        downloadTotalBytes = 0;
        downloadNetworkBytes = 0;
        downloadBytesPerSecond = 0;
        downloadSkippedFiles = 0;
        downloadResumedFiles = 0;
        downloadFailedFiles = 0;
        downloadStartedAtMs = 0;
        downloadFinishedAtMs = 0;
        receiveStatus = "Idle";
        receiveMetrics.reset();
        receiveReportState.reset();
    }

    // --- view -------------------------------------------------------------

    View panel() {
        remoteFilesAdapter = null;
        remoteFilesSummaryTextView = null;
        remoteFilesTotalSummaryTextView = null;
        downloadSelectedButton = null;
        LinearLayout box = column();
        box.addView(receivePanel());
        if (shouldShowRemoteFilesPanel()) {
            box.addView(remoteFilesPanel());
        }
        return box;
    }

    /** In-place refresh of this module's cached views during background updates. */
    void updateDynamicViews() {
        if (receiveConnectionDotView != null) {
            receiveConnectionDotView.setBackground(rounded(receiveConnectionColor(), dp(6), 0, 0));
        }
        if (receiveConnectionLabelView != null) {
            receiveConnectionLabelView.setText(receiveConnectionLabel());
        }
    }

    private View receivePanel() {
        LinearLayout card = card();
        if (receiveSession != null) {
            card.addView(receiveSessionBarView());
            return card;
        }
        card.addView(sectionBoundaryTitle(string(R.string.save_location_config), false), blockParams(0));
        LinearLayout save = row();
        TextView saveText = text(string(R.string.save_to, saveLocationLabel), 14, Color.rgb(38, 56, 79), Typeface.BOLD);
        saveText.setSingleLine(true);
        save.addView(saveText, new LinearLayout.LayoutParams(0, dp(42), 1));
        Button choose = secondaryButton(string(R.string.choose));
        setControlEnabled(choose, canStartReceiveConnection());
        choose.setOnClickListener(v -> host.pickSaveLocation());
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(dp(104), dp(42));
        chooseParams.setMargins(dp(8), 0, 0, 0);
        save.addView(choose, chooseParams);
        card.addView(save, blockParams());
        card.addView(sectionDivider(), dividerParams(dp(14)));
        if (nearby != null) {
            boolean nearbyMode = nearby.isNearbyReceive();
            card.addView(nearby.modeSwitch(nearbyMode, canStartReceiveConnection(), nearby::setNearbyReceive),
                    blockParams(dp(10)));
            if (nearbyMode) {
                card.addView(nearby.receiveSection());
                return card;
            }
        }
        card.addView(text(string(R.string.passphrase_hint), 12, muted(), Typeface.NORMAL), blockParams(dp(10)));
        card.addView(passwordField());
        card.addView(sectionDivider(), dividerParams(dp(12)));
        card.addView(protocolToggle());

        Button primary = primaryButton(string(receivePassword.trim().isEmpty() ? R.string.scan_and_connect : R.string.connect));
        connectButton = primary;
        setControlEnabled(primary, canStartReceiveConnection());
        primary.setOnClickListener(v -> {
            if (canStartReceiveConnection()) {
                if (receivePassword.trim().isEmpty()) scanPassword();
                else startP2PReceive();
            } else {
                if (receiveSession != null) {
                    stopSession();
                }
            }
        });
        card.addView(primary, blockParams(dp(12)));
        Button scan = secondaryButton(string(R.string.scan_and_connect));
        scanConnectButton = scan;
        setControlEnabled(scan, canStartReceiveConnection());
        scan.setVisibility(receivePassword.trim().isEmpty() ? View.GONE : View.VISIBLE);
        scan.setOnClickListener(v -> scanPassword());
        card.addView(scan, blockParams(dp(8)));
        return card;
    }

    private View receiveSessionBarView() {
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        row.setBackground(rounded(Color.rgb(248, 251, 255), dp(8), Color.rgb(226, 232, 240), 1));

        View dot = new View(context());
        dot.setBackground(rounded(receiveConnectionColor(), dp(6), 0, 0));
        receiveConnectionDotView = dot;
        row.addView(dot, new LinearLayout.LayoutParams(dp(12), dp(12)));

        TextView label = text(receiveConnectionLabel(), 14, ink(), Typeface.BOLD);
        label.setSingleLine(false);
        receiveConnectionLabelView = label;
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        labelParams.setMargins(dp(10), 0, dp(8), 0);
        row.addView(label, labelParams);

        if (nearbyTransferId != null) {
            // A Nearby transfer has no passphrase to show.
        } else if (TransferInlineQrState.showReceiveQr(receiveQrRetired, receiveConnectionState())) {
            int qrSize = dp(TransferInlineQrState.inlineQrSizeDp());
            View qr = PassphraseQrView.create(
                    context(), host.ui(), receivePassword,
                    TransferInlineQrState.inlineQrSizeDp(), false,
                    () -> showPasswordQr(),
                    () -> host.toast(R.string.inline_qr_generation_failed));
            row.addView(qr, new LinearLayout.LayoutParams(qrSize, qrSize));
        } else {
            Button passphrase = secondaryButton(string(R.string.passphrase));
            passphrase.setOnClickListener(v -> showPasswordQr());
            row.addView(passphrase, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        }

        Button disconnect = dangerButton(string(nearbyTransferId != null ? R.string.cancel : R.string.disconnect));
        disconnect.setTextSize(14);
        disconnect.setOnClickListener(v -> stopSession());
        LinearLayout.LayoutParams disconnectParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        disconnectParams.setMargins(dp(8), 0, 0, 0);
        row.addView(disconnect, disconnectParams);
        return row;
    }

    private View receiveProgressContent() {
        LinearLayout box = column();
        TextView line = text(displayDownloadStatus(downloadStatus), 14, ink(), Typeface.BOLD);
        line.setSingleLine(false);
        downloadStatusView = line;
        box.addView(line);

        long total = Math.max(downloadTotalBytes, 0);
        long done = Math.max(downloadDoneBytes, 0);
        TextView detail = text(downloadProgressDetail(done, total), 13, muted(), Typeface.BOLD);
        detail.setSingleLine(false);
        downloadDetailView = detail;
        box.addView(detail, blockParams(dp(8)));

        ProgressBar progress = new ProgressBar(context(), null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setProgress(progressValue(done, total));
        downloadProgressBar = progress;
        box.addView(progress, blockParams(dp(6)));

        TextView speed = text(downloadProgressSummary(done, total), 13, Color.rgb(15, 111, 83), Typeface.BOLD);
        downloadSummaryView = speed;
        box.addView(speed, blockParams(dp(4)));
        return box;
    }

    private View remoteFilesPanel() {
        LinearLayout card = card();
        remoteFilesAdapter = null;
        card.addView(sectionTitle(string(R.string.remote_files)));

        List<HttpReceiver.RemoteFile> visible = visibleRemoteFiles();
        boolean hasVisible = !visible.isEmpty();

        LinearLayout pathRow = row();
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        pathRow.addView(remoteBreadcrumbView(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button selectAll = quietTouchButton(string(R.string.select_all));
        setControlEnabled(selectAll, canClickRemoteAction() && hasVisible);
        selectAll.setOnClickListener(v -> selectVisibleRemoteFiles());
        pathRow.addView(selectAll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        Button invert = quietTouchButton(string(R.string.invert_selection));
        setControlEnabled(invert, canClickRemoteAction() && hasVisible);
        invert.setOnClickListener(v -> invertVisibleRemoteFiles());
        pathRow.addView(invert, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        Button refresh = quietTouchButton(string(R.string.refresh));
        setControlEnabled(refresh, canClickRemoteAction());
        refresh.setOnClickListener(v -> refreshRemoteFiles(remoteCurrentPath));
        pathRow.addView(refresh, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        card.addView(pathRow, blockParams(dp(8)));
        if (shouldShowRemoteListStatus()) {
            card.addView(remoteListStatusView(), blockParams(dp(4)));
        }

        boolean currentRoot = normalizeRemotePath(remoteCurrentPath).isEmpty();
        if (remoteFiles.isEmpty() && currentRoot && !remoteCurrentPathMissing) {
            card.addView(text(string(R.string.remote_list_waiting), 13, muted(), Typeface.NORMAL), blockParams(dp(8)));
            return card;
        }

        boolean showParent = !remoteCurrentPath.isEmpty();
        int rowCount = visible.size() + (showParent ? 1 : 0) + (visible.isEmpty() || remoteCurrentPathMissing ? 1 : 0);
        int listHeight = Math.min(dp(340), Math.max(dp(96), rowCount * dp(58) + dp(16)));
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight);
        listParams.setMargins(0, dp(8), 0, 0);

        if (remoteCurrentPathMissing || visible.isEmpty()) {
            LinearLayout emptyBox = column();
            emptyBox.setPadding(dp(6), dp(6), dp(6), dp(6));
            emptyBox.setBackground(rounded(Color.rgb(248, 251, 255), dp(8), Color.rgb(226, 232, 240), 1));
            if (showParent) {
                emptyBox.addView(parentDirectoryRow());
            }
            String message = remoteCurrentPathMissing
                    ? string(R.string.folder_missing)
                    : (currentRoot ? string(R.string.toast_no_remote_files) : string(R.string.folder_empty));
            emptyBox.addView(text(message, 13, muted(), Typeface.NORMAL), blockParams(dp(8)));
            card.addView(emptyBox, listParams);
        } else {
            ListView listView = new InterceptingListView(context());
            listView.setBackground(rounded(Color.rgb(248, 251, 255), dp(8), Color.rgb(226, 232, 240), 1));
            listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
            listView.setDividerHeight(dp(6));
            listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
            listView.setCacheColorHint(Color.TRANSPARENT);
            listView.setPadding(dp(6), dp(6), dp(6), dp(6));
            listView.setClipToPadding(false);
            // Rows hold several controls, so a keyboard must be able to reach each one.
            listView.setItemsCanFocus(true);
            RemoteFilesAdapter adapter = new RemoteFilesAdapter(visible, showParent);
            remoteFilesAdapter = adapter;
            listView.setAdapter(adapter);
            String currentNormalized = normalizeRemotePath(remoteCurrentPath);
            if (currentNormalized.equals(savedListScrollPath)) {
                int targetPos = Math.min(savedListFirstVisiblePosition, Math.max(0, adapter.getCount() - 1));
                listView.setSelectionFromTop(targetPos, savedListTopOffset);
            } else {
                savedListScrollPath = currentNormalized;
                savedListFirstVisiblePosition = 0;
                savedListTopOffset = 0;
            }
            listView.setOnScrollListener(new AbsListView.OnScrollListener() {
                @Override
                public void onScrollStateChanged(AbsListView view, int scrollState) {
                }

                @Override
                public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {
                    if (visibleItemCount == 0) {
                        // Setting the listener reports position 0 before the first layout.
                        return;
                    }
                    savedListScrollPath = currentNormalized;
                    savedListFirstVisiblePosition = firstVisibleItem;
                    View first = view.getChildAt(0);
                    savedListTopOffset = first == null ? 0 : first.getTop() - view.getPaddingTop();
                }
            });
            card.addView(listView, listParams);
        }
        card.addView(remoteFilesSummaryView(), blockParams(dp(10)));
        if (shouldShowDownloadProgress()) {
            card.addView(receiveProgressContent(), blockParams(dp(8)));
        }
        card.addView(remoteDownloadActionBar(), blockParams(dp(10)));
        return card;
    }

    private View remoteDownloadActionBar() {
        LinearLayout box = column();
        box.setPadding(dp(10), dp(10), dp(10), dp(10));
        box.setBackground(rounded(Color.rgb(248, 251, 255), dp(8), Color.rgb(226, 232, 240), 1));
        box.addView(downloadModeToggle());

        LinearLayout actions = row();
        if (receiveDownload != null) {
            Button stop = warningButton(string(R.string.stop_download));
            stop.setOnClickListener(v -> stopReceiveDownload());
            stop.setOnTouchListener((v, event) -> {
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    stopReceiveDownload();
                    return true;
                }
                return false;
            });
            actions.addView(stop, new LinearLayout.LayoutParams(0, dp(42), 1));
        } else {
            Button selected = outlineButton(string(R.string.download_selected));
            downloadSelectedButton = selected;
            boolean canDownloadSelected = canStartRemoteDownload() && !selectedRemotePaths.isEmpty();
            setControlEnabled(selected, canDownloadSelected);
            selected.setOnClickListener(v -> startSelectedDownload());

            Button all = primaryButton(receiveAllButtonLabel());
            setControlEnabled(all, canStartRemoteDownload());
            all.setOnClickListener(v -> refreshAndStartDownload(currentDownloadPaths(), false));

            actions.addView(selected, new LinearLayout.LayoutParams(0, dp(42), 1));
            actions.addView(all, actionParams(dp(42)));
        }
        box.addView(actions, blockParams(dp(10)));
        return box;
    }

    private String receiveAllButtonLabel() {
        return normalizeRemotePath(remoteCurrentPath).isEmpty()
                ? string(R.string.receive_all)
                : string(R.string.receive_current_dir);
    }

    private View parentDirectoryRow() {
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setBackground(rounded(Color.rgb(248, 251, 255), dp(7), Color.rgb(226, 232, 240), 1));

        TextView icon = text("↰", 20, Color.rgb(32, 101, 165), Typeface.BOLD);
        icon.setGravity(Gravity.CENTER);
        row.addView(icon, new LinearLayout.LayoutParams(dp(34), dp(42)));

        LinearLayout labels = column();
        TextView name = text(string(R.string.parent_directory), 13, Color.rgb(32, 101, 165), Typeface.BOLD);
        labels.addView(name);
        labels.addView(text(parentPath(remoteCurrentPath).isEmpty() ? "/" : displayRemotePath(parentPath(remoteCurrentPath)), 12, muted(), Typeface.NORMAL));
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(text("›", 22, muted(), Typeface.BOLD), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setControlEnabled(row, canClickRemoteAction());
        row.setOnClickListener(v -> {
            if (canClickRemoteAction()) {
                browseRemotePath(parentPath(remoteCurrentPath));
            }
        });
        return row;
    }

    private final class RemoteFileRowHolder {
        final LinearLayout root;
        final CheckBox checkBox;
        final TextView icon;
        final LinearLayout labels;
        final TextView name;
        final TextView detail;
        final TextView available;
        final Button more;
        final TextView chevron;
        final GradientDrawable dirBackground;
        final GradientDrawable fileBackground;
        HttpReceiver.RemoteFile boundFile;
        String boundPath = "";
        boolean binding;

        RemoteFileRowHolder() {
            dirBackground = rounded(Color.rgb(246, 250, 255), dp(7), Color.rgb(226, 232, 240), 1);
            fileBackground = rounded(Color.WHITE, dp(7), Color.rgb(226, 232, 240), 1);

            root = row();
            root.setGravity(Gravity.CENTER_VERTICAL);
            root.setPadding(dp(10), dp(6), dp(10), dp(6));

            checkBox = new CheckBox(context());
            checkBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (binding || !canClickRemoteAction() || boundPath.isEmpty()) {
                    return;
                }
                if (isChecked) {
                    excludedRemotePaths.remove(boundPath);
                    selectedRemotePaths.add(boundPath);
                } else {
                    selectedRemotePaths.remove(boundPath);
                    if (hasSelectedParent(boundPath)) {
                        excludedRemotePaths.add(boundPath);
                    } else {
                        excludedRemotePaths.remove(boundPath);
                    }
                }
                updateRemoteSelectionViews();
            });
            root.addView(checkBox, new LinearLayout.LayoutParams(dp(42), dp(42)));

            icon = text("", 20, muted(), Typeface.NORMAL);
            icon.setGravity(Gravity.CENTER);
            root.addView(icon, new LinearLayout.LayoutParams(dp(34), dp(42)));

            labels = column();
            name = text("", 13, ink(), Typeface.BOLD);
            name.setSingleLine(true);
            labels.addView(name);
            detail = text("", 12, muted(), Typeface.NORMAL);
            labels.addView(detail);
            root.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            available = text("\u2713", 14, Color.rgb(32, 151, 102), Typeface.BOLD);
            available.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            root.addView(available);

            more = quietTouchButton("\u22ee");
            more.setContentDescription(string(R.string.received_file_actions));
            more.setOnClickListener(v -> {
                if (boundFile != null && canUseReceivedFileActions()) {
                    showReceivedFileMenu(more, boundFile);
                }
            });
            root.addView(more, new LinearLayout.LayoutParams(dp(42), dp(42)));

            chevron = text("›", 22, Color.rgb(32, 101, 165), Typeface.BOLD);
            root.addView(chevron, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            View.OnClickListener openListener = v -> {
                if (boundFile != null && !boundFile.isDir && canUseReceivedFileActions()) {
                    openReceivedFile(boundFile, false);
                }
            };
            icon.setOnClickListener(openListener);
            labels.setOnClickListener(openListener);
            root.setOnClickListener(v -> {
                if (boundFile != null && boundFile.isDir && canClickRemoteAction()) {
                    browseRemotePath(boundPath);
                }
            });
            root.setTag(this);
        }

        void bind(HttpReceiver.RemoteFile file) {
            binding = true;
            try {
                String normalizedPath = normalizeRemotePath(file.path);
                boundFile = file;
                boundPath = normalizedPath;
                boolean canAct = canClickRemoteAction();
                HttpReceiver.ReceivedTarget target = file.isDir ? null : receivedTargets.get(normalizedPath);
                boolean receivedMarkerVisible = !file.isDir && ReceivedFileActionState.markerVisible(target != null);
                boolean receivedActionsEnabled = ReceivedFileActionState.actionsEnabled(
                        target != null, receiveDownload != null, completionRefresh.isPending());

                root.setBackground(file.isDir ? dirBackground : fileBackground);
                setControlEnabled(root, canAct);
                // Only folders react to a tap on the row itself; a file row would be a dead stop.
                root.setClickable(file.isDir);
                root.setFocusable(file.isDir);

                String displayName = baseName(normalizedPath);
                checkBox.setChecked(isPathSelectedForDownload(normalizedPath));
                checkBox.setContentDescription(displayName);
                setControlEnabled(checkBox, canAct);

                icon.setText(file.isDir ? "📁" : "📄");
                icon.setTextColor(file.isDir ? Color.rgb(32, 101, 165) : muted());
                name.setText(displayName);
                name.setTextColor(file.isDir ? Color.rgb(32, 101, 165) : ink());

                String detailText = file.isDir ? string(R.string.folder) : formatBytes(file.size);
                if (!file.linkTarget.isEmpty()) {
                    detailText = file.size < 0
                            ? string(R.string.link_target_unavailable)
                            : detailText + " · " + string(R.string.symbolic_link);
                }
                if (!file.isDir && file.modifiedMs > 0) {
                    detailText = detailText + "  ·  " + formatTimestamp(file.modifiedMs);
                }
                detail.setText(detailText);

                if (receivedMarkerVisible) {
                    String openDescription = string(R.string.open) + " " + displayName;
                    icon.setContentDescription(openDescription);
                    icon.setClickable(true);
                    icon.setFocusable(true);
                    setControlEnabled(icon, receivedActionsEnabled);
                    labels.setContentDescription(openDescription);
                    labels.setClickable(true);
                    labels.setFocusable(true);
                    setControlEnabled(labels, receivedActionsEnabled);
                    available.setVisibility(View.VISIBLE);
                    more.setVisibility(View.VISIBLE);
                    setControlEnabled(more, receivedActionsEnabled);
                } else {
                    icon.setContentDescription(null);
                    icon.setClickable(false);
                    icon.setFocusable(false);
                    icon.setEnabled(true);
                    icon.setAlpha(1.0f);
                    labels.setContentDescription(null);
                    labels.setClickable(false);
                    labels.setFocusable(false);
                    labels.setEnabled(true);
                    labels.setAlpha(1.0f);
                    available.setVisibility(View.GONE);
                    more.setVisibility(View.GONE);
                }
                chevron.setVisibility(file.isDir ? View.VISIBLE : View.GONE);
            } finally {
                binding = false;
            }
        }
    }

    private final class RemoteFilesAdapter extends BaseAdapter {
        private static final int TYPE_PARENT = 0;
        private static final int TYPE_ENTRY = 1;

        private final List<HttpReceiver.RemoteFile> items;
        private final boolean showParent;

        RemoteFilesAdapter(List<HttpReceiver.RemoteFile> items, boolean showParent) {
            this.items = items;
            this.showParent = showParent;
        }

        @Override
        public int getCount() {
            return items.size() + (showParent ? 1 : 0);
        }

        @Override
        public Object getItem(int position) {
            if (showParent && position == 0) {
                return null;
            }
            return items.get(showParent ? position - 1 : position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return (showParent && position == 0) ? TYPE_PARENT : TYPE_ENTRY;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (getItemViewType(position) == TYPE_PARENT) {
                return convertView != null ? convertView : parentDirectoryRow();
            }
            RemoteFileRowHolder holder;
            if (convertView != null && convertView.getTag() instanceof RemoteFileRowHolder) {
                holder = (RemoteFileRowHolder) convertView.getTag();
            } else {
                holder = new RemoteFileRowHolder();
            }
            holder.bind(items.get(showParent ? position - 1 : position));
            return holder.root;
        }
    }

    private void showReceivedFileMenu(View anchor, HttpReceiver.RemoteFile file) {
        if (!canUseReceivedFileActions()) {
            return;
        }
        PopupMenu menu = new PopupMenu(context(), anchor);
        menu.getMenu().add(0, 1, 0, R.string.open);
        menu.getMenu().add(0, 2, 1, R.string.open_with);
        menu.getMenu().add(0, 3, 2, R.string.share_file);
        menu.getMenu().add(0, 4, 3, R.string.file_information);
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    openReceivedFile(file, false);
                    return true;
                case 2:
                    openReceivedFile(file, true);
                    return true;
                case 3:
                    withCurrentReceivedTarget(
                            file, (target, saveLabel) -> ReceivedFileActions.share(context(), target));
                    return true;
                case 4:
                    withCurrentReceivedTarget(
                            file, (target, saveLabel) ->
                                    ReceivedFileActions.showInfo(context(), target, saveLabel));
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void openReceivedFile(HttpReceiver.RemoteFile file, boolean chooser) {
        withCurrentReceivedTarget(
                file, (target, saveLabel) ->
                        ReceivedFileActions.open(context(), target, chooser));
    }

    private void withCurrentReceivedTarget(
            HttpReceiver.RemoteFile file,
            BiConsumer<HttpReceiver.ReceivedTarget, String> action) {
        if (!canUseReceivedFileActions()) {
            return;
        }
        long runId = receiveRunId;
        long checkId = ++receivedTargetCheckId;
        String checkedPath = normalizeRemotePath(remoteCurrentPath);
        Uri tree = saveTreeUri;
        String checkedTree = treeSnapshot(tree);
        String checkedSaveLabel = saveLocationLabel;
        Context checkContext = applicationContext();
        new Thread(() -> {
            Map<String, HttpReceiver.ReceivedTarget> checked;
            RuntimeException resolutionFailure = null;
            try {
                checked = HttpReceiver.findReceivedTargets(
                        checkContext, tree, Collections.singletonList(file));
            } catch (RuntimeException error) {
                checked = Collections.emptyMap();
                resolutionFailure = error;
            }
            Map<String, HttpReceiver.ReceivedTarget> resolved = checked;
            RuntimeException failure = resolutionFailure;
            host.mainHandler().post(() -> {
                if (!isReceivedTargetCheckCurrent(
                        runId, checkId, checkedPath, checkedTree, checkedSaveLabel)) {
                    return;
                }
                if (!canUseReceivedFileActions()) {
                    return;
                }
                String normalizedPath = normalizeRemotePath(file.path);
                if (failure != null) {
                    removeReceivedTarget(normalizedPath);
                    return;
                }
                HttpReceiver.ReceivedTarget target = resolved.get(normalizedPath);
                if (target == null) {
                    removeReceivedTarget(normalizedPath);
                    return;
                }
                receivedTargets.put(normalizedPath, target);
                try {
                    action.accept(target, checkedSaveLabel);
                } catch (ActivityNotFoundException error) {
                    host.toast(R.string.toast_received_file_no_handler);
                } catch (SecurityException | IllegalArgumentException error) {
                    removeReceivedTarget(normalizedPath);
                }
            });
        }, "gonc-received-file-action-check").start();
    }

    private void removeReceivedTarget(String normalizedPath) {
        receivedTargets.remove(normalizedPath);
        host.toast(R.string.toast_received_file_unavailable);
        if (remoteFilesAdapter != null) {
            remoteFilesAdapter.notifyDataSetChanged();
        } else {
            host.requestRender();
        }
    }

    private boolean canUseReceivedFileActions() {
        return !shutdown && ReceivedFileActionState.actionsEnabled(
                true, receiveDownload != null, completionRefresh.isPending());
    }

    private void refreshReceivedTargets(long runId, String checkedPath) {
        refreshReceivedTargets(runId, checkedPath, 0L);
    }

    private void refreshReceivedTargets(
            long runId, String checkedPath, long completionRefreshToken) {
        long checkId = ++receivedTargetCheckId;
        List<HttpReceiver.RemoteFile> snapshot = new ArrayList<>(visibleRemoteFiles());
        Set<String> candidatePaths = new HashSet<>();
        for (HttpReceiver.RemoteFile file : snapshot) {
            if (file != null && !file.isDir) {
                candidatePaths.add(normalizeRemotePath(file.path));
            }
        }
        Uri tree = saveTreeUri;
        String normalizedCheckedPath = normalizeRemotePath(checkedPath);
        String checkedTree = treeSnapshot(tree);
        String checkedSaveLabel = saveLocationLabel;
        Context checkContext = applicationContext();
        boolean retry = ReceivedTargetRefresh.shouldRetry(
                completionRefreshToken != 0L, downloadFinishedAtMs, System.currentTimeMillis());
        new Thread(() -> {
            Map<String, HttpReceiver.ReceivedTarget> checked;
            RuntimeException resolutionFailure = null;
            try {
                if (retry) {
                    checked = ReceivedTargetRefresh.collect(
                            candidatePaths.size(),
                            () -> HttpReceiver.findReceivedTargets(checkContext, tree, snapshot),
                            Thread::sleep);
                } else {
                    checked = HttpReceiver.findReceivedTargets(checkContext, tree, snapshot);
                }
            } catch (RuntimeException error) {
                checked = Collections.emptyMap();
                resolutionFailure = error;
            }
            Map<String, HttpReceiver.ReceivedTarget> resolved = checked;
            RuntimeException failure = resolutionFailure;
            host.mainHandler().post(() -> {
                if (shutdown || !isCurrentRun(runId)) {
                    return;
                }
                boolean updated = false;
                try {
                    if (!isReceivedTargetCheckCurrent(
                            runId, checkId, normalizedCheckedPath, checkedTree, checkedSaveLabel)) {
                        return;
                    }
                    if (completionRefreshToken == 0L
                            && (receiveDownload != null || completionRefresh.isPending())) {
                        return;
                    }
                    if (failure == null) {
                        for (HttpReceiver.RemoteFile file : snapshot) {
                            receivedTargets.remove(normalizeRemotePath(file.path));
                        }
                        receivedTargets.putAll(resolved);
                        updated = true;
                    }
                } finally {
                    // Finish ownership even when the directory snapshot is stale.
                    // Otherwise an obsolete result can leave the module busy forever.
                    boolean completed = completionRefresh.finish(completionRefreshToken);
                    if (completed) {
                        host.refreshForegroundService();
                        host.requestRender();
                    } else if (updated) {
                        if (remoteFilesAdapter != null) {
                            remoteFilesAdapter.notifyDataSetChanged();
                        } else {
                            host.requestRender();
                        }
                    }
                }
            });
        }, "gonc-received-file-check").start();
    }

    private boolean isReceivedTargetCheckCurrent(
            long runId,
            long checkId,
            String checkedPath,
            String checkedTree,
            String checkedSaveLabel) {
        return ReceivedTargetCheckGuard.isCurrent(
                runId,
                receiveRunId,
                checkId,
                receivedTargetCheckId,
                checkedPath,
                normalizeRemotePath(remoteCurrentPath),
                checkedTree,
                treeSnapshot(saveTreeUri),
                checkedSaveLabel,
                saveLocationLabel,
                shutdown);
    }

    private String treeSnapshot(Uri tree) {
        return tree == null ? null : tree.toString();
    }

    private Context applicationContext() {
        Context current = context();
        Context application = current.getApplicationContext();
        return application == null ? current : application;
    }

    private View remoteBreadcrumbView() {
        LinearLayout crumbs = row();
        crumbs.setGravity(Gravity.CENTER_VERTICAL);
        String current = normalizeRemotePath(remoteCurrentPath);
        addBreadcrumbPart(crumbs, "/", "");
        if (!current.isEmpty()) {
            StringBuilder path = new StringBuilder();
            for (String part : current.split("/")) {
                if (part.isEmpty()) {
                    continue;
                }
                crumbs.addView(text("›", 16, muted(), Typeface.BOLD));
                if (path.length() > 0) {
                    path.append('/');
                }
                path.append(part);
                addBreadcrumbPart(crumbs, part, path.toString());
            }
        }
        return crumbs;
    }

    private void addBreadcrumbPart(LinearLayout row, String label, String path) {
        TextView part = text(label, 13, Color.rgb(32, 101, 165), Typeface.BOLD);
        part.setSingleLine(true);
        part.setPadding(dp(6), dp(6), dp(6), dp(6));
        part.setBackground(rounded(Color.TRANSPARENT, dp(6), 0, 0));
        setControlEnabled(part, canClickRemoteAction());
        part.setOnClickListener(v -> {
            if (canClickRemoteAction()) {
                browseRemotePath(path);
            }
        });
        row.addView(part, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private String receiveConnectionLabel() {
        if (receiveSession == null) {
            return string(R.string.connection_disconnected);
        }
        if (nearbyTransferId != null) {
            return context().getString(R.string.nearby_receiving_from, nearbyPeerName);
        }
        return host.ui().connectionLabel(receiveMetrics);
    }

    private int receiveConnectionColor() {
        if (receiveSession == null) {
            return Color.rgb(148, 163, 184);
        }
        return host.ui().connectionColor(receiveConnectionState());
    }

    private String receiveConnectionState() {
        if (receiveSession == null) {
            return "disconnected";
        }
        return host.ui().connectionState(receiveMetrics);
    }

    private View remoteFilesSummaryView() {
        LinearLayout box = column();
        TextView selected = text(selectionSummaryText(), 14, ink(), Typeface.BOLD);
        selected.setSingleLine(false);
        remoteFilesSummaryTextView = selected;
        box.addView(selected);

        TextView total = text(remoteTotalSummaryText(), 12, muted(), Typeface.NORMAL);
        total.setSingleLine(false);
        remoteFilesTotalSummaryTextView = total;
        box.addView(total, blockParams(dp(3)));
        return box;
    }

    private void updateRemoteSelectionViews() {
        if (remoteFilesAdapter != null) {
            remoteFilesAdapter.notifyDataSetChanged();
        }
        if (remoteFilesSummaryTextView != null) {
            remoteFilesSummaryTextView.setText(selectionSummaryText());
        }
        if (remoteFilesTotalSummaryTextView != null) {
            remoteFilesTotalSummaryTextView.setText(remoteTotalSummaryText());
        }
        if (downloadSelectedButton != null) {
            setControlEnabled(downloadSelectedButton, canStartRemoteDownload() && !selectedRemotePaths.isEmpty());
        }
    }

    private String selectionSummaryText() {
        SelectionSummary selected = selectedRemoteSummary();
        String summary = string(R.string.selection_summary, selectedRemotePaths.size(), formatBytes(selected.bytes));
        if (!excludedRemotePaths.isEmpty()) {
            summary += " · " + string(R.string.selection_excluded, excludedRemotePaths.size());
        }
        return summary;
    }

    private String remoteTotalSummaryText() {
        return string(R.string.remote_total_summary, remoteFileCount, remoteDirCount, formatBytes(remoteTotalBytes));
    }

    private SelectionSummary selectedRemoteSummary() {
        SelectionSummary summary = new SelectionSummary();
        if (selectedRemotePaths.isEmpty()) {
            return summary;
        }
        for (HttpReceiver.RemoteFile file : remoteFiles) {
            if (!file.isDir && isPathSelectedForDownload(file.path)) {
                summary.files++;
                summary.bytes += Math.max(0, file.size);
            }
        }
        return summary;
    }

    private boolean canStartRemoteDownload() {
        return canClickRemoteAction()
                && "connected".equals(receiveConnectionState())
                && !remoteCurrentPathMissing
                && hasCurrentDirectoryFiles();
    }

    private boolean shouldShowDownloadProgress() {
        return receiveDownload != null
                || "Receive complete".equals(downloadStatus)
                || "Receive complete with failures".equals(downloadStatus)
                || "Receive failed".equals(downloadStatus);
    }

    private boolean shouldShowRemoteListStatus() {
        if (isRemoteListBusy()) {
            return true;
        }
        String status = remoteListStatus == null ? "" : remoteListStatus.trim();
        return "Remote list failed".equals(status)
                || "Remote refresh failed".equals(status)
                || "Failed".equals(status)
                || "Remote path missing".equals(status);
    }

    private View remoteListStatusView() {
        LinearLayout row = row();
        row.setGravity(Gravity.CENTER_VERTICAL);
        if (isRemoteListBusy()) {
            ProgressBar spinner = new ProgressBar(context(), null, android.R.attr.progressBarStyleSmall);
            spinner.setIndeterminate(true);
            LinearLayout.LayoutParams spinnerParams = new LinearLayout.LayoutParams(dp(22), dp(22));
            spinnerParams.setMargins(0, 0, dp(8), 0);
            row.addView(spinner, spinnerParams);
        }
        TextView view = text(displayRemoteListStatus(), 12, remoteListStatusColor(), Typeface.BOLD);
        view.setSingleLine(false);
        row.addView(view, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    private boolean isRemoteListBusy() {
        String status = remoteListStatus == null ? "" : remoteListStatus.trim();
        return status.startsWith("Fetching ") || "Refreshing remote file list".equals(status);
    }

    private String displayRemoteListStatus() {
        String status = remoteListStatus == null ? "" : remoteListStatus.trim();
        if (status.isEmpty() || "Idle".equals(status)) {
            return string(R.string.status_idle);
        }
        if ("Waiting for peer".equals(status)) {
            return string(R.string.connection_waiting_peer);
        }
        if (status.startsWith("Fetching ")) {
            return string(R.string.remote_list_fetching, status.substring("Fetching ".length()));
        }
        if ("Refreshing remote file list".equals(status)) {
            return string(R.string.remote_list_refreshing);
        }
        if ("Remote list ready".equals(status)) {
            return string(R.string.remote_list_ready_status);
        }
        if ("Remote list refreshed".equals(status)) {
            return string(R.string.remote_list_refreshed_status);
        }
        if ("No remote files".equals(status)) {
            return string(R.string.toast_no_remote_files);
        }
        if ("Remote path missing".equals(status)) {
            return string(R.string.folder_missing);
        }
        if ("Remote list failed".equals(status) || "Remote refresh failed".equals(status) || "Failed".equals(status)) {
            return string(R.string.remote_list_failed_status);
        }
        if ("Stopped".equals(status)) {
            return string(R.string.status_stopped);
        }
        return status;
    }

    private int remoteListStatusColor() {
        String status = remoteListStatus == null ? "" : remoteListStatus.trim();
        if ("Remote list ready".equals(status) || "Remote list refreshed".equals(status)) {
            return Color.rgb(15, 111, 83);
        }
        if ("Remote list failed".equals(status) || "Remote refresh failed".equals(status) || "Failed".equals(status) || "Remote path missing".equals(status)) {
            return Color.rgb(201, 63, 63);
        }
        if ("Waiting for peer".equals(status) || status.startsWith("Fetching ") || "Refreshing remote file list".equals(status)) {
            return Color.rgb(172, 103, 22);
        }
        return muted();
    }

    private String displayDownloadStatus(String status) {
        if ("Idle".equals(status)) {
            return string(R.string.status_idle);
        }
        if ("Preparing download".equals(status)) {
            return string(R.string.status_preparing_download);
        }
        if ("Receive complete".equals(status)) {
            return string(R.string.status_receive_complete);
        }
        if ("Receive complete with failures".equals(status)) {
            return string(R.string.status_receive_complete_with_failures);
        }
        if ("Receive failed".equals(status)) {
            return string(R.string.status_receive_failed);
        }
        if ("Stopped".equals(status)) {
            return string(R.string.status_stopped);
        }
        if (status != null && status.startsWith("Receiving ")) {
            return string(R.string.status_receiving, status.substring("Receiving ".length()));
        }
        return status == null ? "" : status;
    }

    private View downloadModeToggle() {
        LinearLayout box = column();
        LinearLayout line = row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text(string(R.string.mode), 12, muted(), Typeface.BOLD);
        line.addView(label, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));
        Button resume = segmentedButton(string(R.string.resume), resumeDownloads);
        setControlEnabled(resume, receiveDownload == null);
        resume.setOnClickListener(v -> {
            if (receiveDownload == null) {
                resumeDownloads = true;
                host.requestRender();
            }
        });
        Button overwrite = segmentedButton(string(R.string.overwrite), !resumeDownloads);
        setControlEnabled(overwrite, receiveDownload == null);
        overwrite.setOnClickListener(v -> {
            if (receiveDownload == null) {
                resumeDownloads = false;
                host.requestRender();
            }
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(30), 1);
        params.setMargins(dp(8), 0, 0, 0);
        line.addView(resume, params);
        line.addView(overwrite, actionParams(dp(30)));
        box.addView(line);
        box.addView(text(string(R.string.resume_overwrite_hint), 12, muted(), Typeface.NORMAL), blockParams(dp(4)));
        return box;
    }

    private boolean canClickRemoteAction() {
        return receiveDownload == null
                && !completionRefresh.isPending()
                && remoteListSession == null;
    }

    private boolean canStartReceiveConnection() {
        return receiveSession == null
                && ReceivedFileActionState.canStartNewConnection(
                receiveDownload != null, completionRefresh.isPending());
    }

    private void browseRemotePath(String path) {
        if (!canClickRemoteAction()) {
            return;
        }
        remoteCurrentPath = normalizeRemotePath(path);
        savedListScrollPath = remoteCurrentPath;
        savedListFirstVisiblePosition = 0;
        savedListTopOffset = 0;
        remoteListStatus = remoteFiles.isEmpty() ? "No remote files" : "Remote list ready";
        host.requestRender();
        refreshReceivedTargets(receiveRunId, remoteCurrentPath);
    }

    private List<String> currentDownloadPaths() {
        List<String> paths = new ArrayList<>();
        paths.add(normalizeRemotePath(remoteCurrentPath));
        return paths;
    }

    private void startSelectedDownload() {
        if (receiveEndpoint == null || !receiveEndpoint.startsWith("http://")) {
            remoteListStatus = "Waiting for peer";
            host.toast(R.string.toast_peer_not_connected);
            host.requestRender();
            return;
        }
        if (!"connected".equals(receiveConnectionState())) {
            remoteListStatus = "Waiting for peer";
            host.toast(R.string.toast_peer_not_connected);
            host.requestRender();
            return;
        }
        if (selectedRemotePaths.isEmpty()) {
            host.toast(R.string.toast_select_download_files);
            return;
        }
        if (!ensureDefaultSavePermission()) {
            return;
        }
        List<HttpReceiver.RemoteFile> files = selectedRemoteFiles();
        if (files.isEmpty()) {
            host.toast(R.string.toast_no_remote_files);
            return;
        }
        remoteListStatus = "Remote list ready";
        startReceiveDownload(receiveEndpoint, receiveRunId, files);
        host.requestRender();
    }

    private List<HttpReceiver.RemoteFile> selectedRemoteFiles() {
        List<HttpReceiver.RemoteFile> files = new ArrayList<>();
        for (HttpReceiver.RemoteFile file : remoteFiles) {
            if (isPathSelectedForDownload(file.path)) {
                files.add(file);
            }
        }
        return files;
    }

    private List<HttpReceiver.RemoteFile> filterSelectedRemoteFiles(List<HttpReceiver.RemoteFile> files) {
        List<HttpReceiver.RemoteFile> selected = new ArrayList<>();
        if (files == null || files.isEmpty()) {
            return selected;
        }
        for (HttpReceiver.RemoteFile file : files) {
            if (isPathSelectedForDownload(file.path)) {
                selected.add(file);
            }
        }
        return selected;
    }

    private boolean isPathSelectedForDownload(String path) {
        return RemoteSelectionRules.isSelected(path, selectedRemotePaths, excludedRemotePaths);
    }

    private boolean hasSelectedParent(String path) {
        return RemoteSelectionRules.hasSelectedParent(path, selectedRemotePaths);
    }

    private void selectVisibleRemoteFiles() {
        for (HttpReceiver.RemoteFile file : visibleRemoteFiles()) {
            String path = normalizeRemotePath(file.path);
            excludedRemotePaths.remove(path);
            selectedRemotePaths.add(path);
        }
        updateRemoteSelectionViews();
    }

    private void invertVisibleRemoteFiles() {
        for (HttpReceiver.RemoteFile file : visibleRemoteFiles()) {
            String path = normalizeRemotePath(file.path);
            if (isPathSelectedForDownload(path)) {
                selectedRemotePaths.remove(path);
                if (hasSelectedParent(path)) {
                    excludedRemotePaths.add(path);
                } else {
                    excludedRemotePaths.remove(path);
                }
            } else {
                excludedRemotePaths.remove(path);
                selectedRemotePaths.add(path);
            }
        }
        updateRemoteSelectionViews();
    }

    private boolean hasCurrentDirectoryFiles() {
        String current = normalizeRemotePath(remoteCurrentPath);
        if (current.isEmpty()) {
            return !remoteFiles.isEmpty();
        }
        String prefix = current + "/";
        for (HttpReceiver.RemoteFile file : remoteFiles) {
            String path = normalizeRemotePath(file.path);
            if (path.equals(current) || path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private void invalidateRemoteFilesCache(boolean resetScroll) {
        remoteFilesRevision++;
        cachedVisibleRevision = -1L;
        cachedVisiblePath = null;
        cachedVisibleRemoteFiles = Collections.emptyList();
        if (resetScroll) {
            savedListScrollPath = null;
            savedListFirstVisiblePosition = 0;
            savedListTopOffset = 0;
        }
    }

    private List<HttpReceiver.RemoteFile> visibleRemoteFiles() {
        String current = normalizeRemotePath(remoteCurrentPath);
        if (cachedVisibleRevision == remoteFilesRevision && current.equals(cachedVisiblePath)) {
            return cachedVisibleRemoteFiles;
        }
        Map<String, HttpReceiver.RemoteFile> visible = new LinkedHashMap<>();
        for (HttpReceiver.RemoteFile file : remoteFiles) {
            String path = normalizeRemotePath(file.path);
            if (path.isEmpty() || path.equals(current)) {
                continue;
            }
            if (parentPath(path).equals(current)) {
                visible.put(path, file);
                continue;
            }
            if (isDescendantOf(path, current)) {
                String childPath = firstChildPath(path, current);
                if (!visible.containsKey(childPath)) {
                    HttpReceiver.RemoteFile dir = new HttpReceiver.RemoteFile();
                    dir.name = baseName(childPath);
                    dir.path = childPath;
                    dir.isDir = true;
                    dir.size = 0;
                    visible.put(childPath, dir);
                }
            }
        }
        List<Map.Entry<String, HttpReceiver.RemoteFile>> entries = new ArrayList<>(visible.entrySet());
        entries.sort((left, right) -> {
            HttpReceiver.RemoteFile leftFile = left.getValue();
            HttpReceiver.RemoteFile rightFile = right.getValue();
            if (leftFile.isDir != rightFile.isDir) {
                return leftFile.isDir ? -1 : 1;
            }
            return baseNameOfNormalized(left.getKey()).compareToIgnoreCase(baseNameOfNormalized(right.getKey()));
        });
        List<HttpReceiver.RemoteFile> sorted = new ArrayList<>(entries.size());
        for (Map.Entry<String, HttpReceiver.RemoteFile> entry : entries) {
            sorted.add(entry.getValue());
        }
        cachedVisiblePath = current;
        cachedVisibleRevision = remoteFilesRevision;
        cachedVisibleRemoteFiles = sorted;
        return sorted;
    }

    private static String baseNameOfNormalized(String normalizedPath) {
        if (normalizedPath.isEmpty()) {
            return "/";
        }
        int slash = normalizedPath.lastIndexOf('/');
        return slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
    }

    private boolean isDescendantOf(String path, String parent) {
        if (parent.isEmpty()) {
            return path.contains("/");
        }
        return path.startsWith(parent + "/") && path.substring(parent.length() + 1).contains("/");
    }

    private String firstChildPath(String path, String parent) {
        String rest = parent.isEmpty() ? path : path.substring(parent.length() + 1);
        int slash = rest.indexOf('/');
        String child = slash >= 0 ? rest.substring(0, slash) : rest;
        return parent.isEmpty() ? child : parent + "/" + child;
    }

    private String parentPath(String path) {
        return RemoteSelectionRules.parentPath(path);
    }

    private String baseName(String path) {
        return RemoteSelectionRules.baseName(path);
    }

    private String displayRemotePath(String path) {
        String normalized = normalizeRemotePath(path);
        return normalized.isEmpty() ? "/" : "/" + normalized;
    }

    private String normalizeRemotePath(String path) {
        return RemoteSelectionRules.normalizePath(path);
    }

    private View passwordField() {
        boolean locked = receiveSession != null;
        LinearLayout box = column();
        LinearLayout line = row();
        EditText input = new EditText(context());
        input.setSingleLine(true);
        input.setText(receivePassword);
        input.setTextColor(ink());
        input.setTextSize(15);
        input.setHint(string(R.string.receive_passphrase_placeholder));
        input.setHintTextColor(Color.rgb(148, 163, 184));
        input.setPadding(dp(12), 0, dp(12), 0);
        input.setBackground(rounded(Color.WHITE, dp(6), Color.rgb(203, 215, 230), 1));
        input.setEnabled(!locked);
        input.setTextColor(ink());
        applyPasswordVisibility(input);
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (receiveSession != null) {
                    return;
                }
                receivePassword = s.toString();
                revealPasswordTemporarily(input);
                if (connectButton != null) connectButton.setText(receivePassword.trim().isEmpty() ? R.string.scan_and_connect : R.string.connect);
                if (scanConnectButton != null) scanConnectButton.setVisibility(receivePassword.trim().isEmpty() ? View.GONE : View.VISIBLE);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        line.addView(input, new LinearLayout.LayoutParams(0, dp(46), 1));

        box.addView(line, blockParams(dp(8)));

        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setBackground(rounded(Color.WHITE, dp(6), Color.rgb(203, 215, 230), 1));
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setMinimumWidth(0);
        View random = host.ui().iconButton(R.drawable.ic_key_random, R.string.random_passphrase, this::randomizePassword);
        View paste = host.ui().iconButton(R.drawable.ic_key_paste, R.string.paste, this::pastePassword);
        View qr = host.ui().iconButton(R.drawable.ic_key_qr, R.string.qr, this::showPasswordQr);
        setControlEnabled(random, !locked);
        setControlEnabled(paste, !locked);
        line.addView(random, new LinearLayout.LayoutParams(dp(40), dp(46)));
        line.addView(paste, new LinearLayout.LayoutParams(dp(40), dp(46)));
        line.addView(qr, new LinearLayout.LayoutParams(dp(40), dp(46)));
        return box;
    }

    private void applyPasswordVisibility(EditText input) {
        input.setTransformationMethod(receivePasswordVisible ? null : PasswordTransformationMethod.getInstance());
        input.setSelection(input.getText().length());
    }

    private void revealPasswordTemporarily() {
        revealPasswordTemporarily(null);
    }

    private void revealPasswordTemporarily(EditText input) {
        receivePasswordVisible = true;
        int token = ++receivePasswordVisibilityToken;
        if (input != null) {
            applyPasswordVisibility(input);
        }
        host.mainHandler().postDelayed(() -> {
            if (receivePasswordVisibilityToken != token) {
                return;
            }
            receivePasswordVisible = false;
            if (input != null && input.isAttachedToWindow()) {
                applyPasswordVisibility(input);
            } else {
                host.requestRender();
            }
        }, 5000);
    }

    private void hidePassword() {
        receivePasswordVisible = false;
        receivePasswordVisibilityToken++;
    }

    private void randomizePassword() {
        if (receiveSession != null) {
            return;
        }
        receivePassword = Passwords.generate();
        revealPasswordTemporarily();
        host.log("info", "Passphrase randomized");
        host.requestRender();
    }

    private View protocolToggle() {
        LinearLayout box = column();
        CheckBox checkBox = new CheckBox(context());
        checkBox.setText(string(R.string.use_udp_protocol));
        checkBox.setTextColor(Color.rgb(64, 81, 105));
        checkBox.setTextSize(14);
        checkBox.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        checkBox.setChecked(receiveUseUdp);
        setControlEnabled(checkBox, receiveSession == null);
        checkBox.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (receiveSession != null) {
                return;
            }
            receiveUseUdp = isChecked;
        });
        box.addView(checkBox);
        TextView hint = text(string(R.string.use_udp_protocol_hint), 12, muted(), Typeface.NORMAL);
        hint.setPadding(dp(4), 0, 0, 0);
        box.addView(hint);
        return box;
    }

    // --- passphrase actions ----------------------------------------------

    private void pastePassword() {
        if (receiveSession != null) {
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) context().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip() || clipboard.getPrimaryClip() == null) {
            host.toast(R.string.toast_clipboard_empty);
            return;
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip.getItemCount() == 0) {
            host.toast(R.string.toast_clipboard_empty);
            return;
        }
        CharSequence value = clip.getItemAt(0).coerceToText(context());
        if (value != null) {
            receivePassword = value.toString().trim();
            revealPasswordTemporarily();
            host.log("info", "Passphrase pasted");
            host.requestRender();
        }
    }

    private void showPasswordQr() {
        final long dialogRun = receiveRunId;
        host.showPassphraseQr(receivePassword.trim(), canStartReceiveConnection(), value -> {
            if (!canStartReceiveConnection() || dialogRun != receiveRunId) return;
            receivePassword = value;
            host.requestRender();
        });
    }

    private void scanPassword() {
        if (!canStartReceiveConnection()) {
            return;
        }
        final long scanRun = receiveRunId;
        host.scanPassphrase(result -> {
            if (!canStartReceiveConnection() || scanRun != receiveRunId) {
                return;
            }
            receivePassword = result.trim();
            revealPasswordTemporarily();
            host.log("info", "Passphrase scanned");
            host.requestRender();
            startP2PReceive();
        });
    }

    // --- session ----------------------------------------------------------

    private void startP2PReceive() {
        if (!canStartReceiveConnection()) {
            return;
        }
        String passphrase = receivePassword.trim();
        if (passphrase.isEmpty()) {
            host.toast(R.string.toast_passphrase_required);
            return;
        }
        if (Passwords.isWeak(passphrase)) {
            host.toast(R.string.toast_passphrase_weak);
            return;
        }
        hidePassword();
        PassphraseQrView.clearCache();
        resetForNewRun();
        nearbyTransferId = null;
        nearbyAutoDownloadRun = 0;
        receiveStatus = "Preparing";
        host.log("info", "Start receiving requested");
        receiveQrRetired = TransferInlineQrState.newReceiveRunRetired();
        long runId = ++receiveRunId;
        GoncBridge.Session started = host.bridge().startP2PReceive(
                context(), passphrase, receiveUseUdp, callback(runId));
        receiveSession = started;
        if (started != null) {
            receiveDownloadId++;
            receivedTargets.clear();
            receivedTargetCheckId++;
            completionRefresh.cancel();
        }
        host.refreshForegroundService();
        host.requestRender();
    }

    /** Clears the previous run's list and download state. */
    private void resetForNewRun() {
        receiveMetrics.reset();
        receiveReportState.reset();
        remoteListStatus = "Waiting for peer";
        downloadStatus = "Idle";
        downloadDoneFiles = 0;
        downloadTotalFiles = 0;
        downloadDoneBytes = 0;
        downloadTotalBytes = 0;
        downloadNetworkBytes = 0;
        downloadBytesPerSecond = 0;
        downloadSkippedFiles = 0;
        downloadResumedFiles = 0;
        downloadFailedFiles = 0;
        downloadStartedAtMs = 0;
        downloadFinishedAtMs = 0;
        receiveEndpoint = "";
        remoteCurrentPath = "";
        remoteCurrentPathMissing = false;
        remoteFiles.clear();
        invalidateRemoteFilesCache(true);
        selectedRemotePaths.clear();
        excludedRemotePaths.clear();
        remoteFileCount = 0;
        remoteDirCount = 0;
        remoteTotalBytes = 0;
    }

    private GoncBridge.EventCallback callback(long runId) {
        return new GoncBridge.EventCallback() {
            @Override
            public void onEvent(String level, String message) {
                host.mainHandler().post(() -> {
                    if (!isActiveRun(runId)) {
                        return;
                    }
                    // Connection state comes exclusively from P2PReport and session callbacks.
                    host.log(level, message);
                    host.requestBackgroundRender();
                    host.refreshForegroundService();
                });
            }

            @Override
            public void onP2PReport(String topic, String side, String status, String network, String mode, String peer, long timestamp, long pid) {
                host.mainHandler().post(() -> {
                    if (!isActiveRun(runId)) {
                        return;
                    }
                    if (!receiveReportState.accept(topic, status)) return;
                    host.updateMetricsFromReport(receiveMetrics, topic, status, network, mode, peer);
                    boolean wasRetired = receiveQrRetired;
                    receiveQrRetired = TransferInlineQrState.retireReceiveQr(receiveQrRetired, status);
                    receiveQrRetired = TransferInlineQrState.retireReceiveQr(
                            receiveQrRetired, receiveConnectionState());
                    if (!wasRetired && receiveQrRetired
                            && TransferInlineQrState.shouldClearQrCache(receiveRunId, runId)) {
                        PassphraseQrView.clearCache();
                    }
                    host.requestRender();
                    host.refreshForegroundService();
                });
            }

            @Override
            public void onTraffic(String side, long inBytes, long outBytes, double inBps, double outBps, long elapsed, long connCount, boolean isFinal) {
                host.mainHandler().post(() -> {
                    if (!isActiveRun(runId)) {
                        return;
                    }
                    host.updateMetricsFromTraffic(receiveMetrics, inBytes, outBytes, inBps, outBps);
                    host.requestBackgroundRender();
                    host.refreshForegroundService();
                });
            }

            @Override
            public void onReady(String endpoint) {
                host.mainHandler().post(() -> {
                    if (!isActiveRun(runId)) {
                        return;
                    }
                    receiveStatus = "Ready";
                    receiveMetrics.p2pStatus = "connected";
                    receiveQrRetired = TransferInlineQrState.retireReceiveQr(receiveQrRetired, "ready");
                    if (TransferInlineQrState.shouldClearQrCache(receiveRunId, runId)) {
                        PassphraseQrView.clearCache();
                    }
                    host.log("info", "Ready: " + endpoint);
                    loadRemoteFiles(endpoint, runId);
                    host.requestRender();
                    host.refreshForegroundService();
                });
            }

            @Override
            public void onStopped() {
                host.mainHandler().post(() -> {
                    if (!isCurrentRun(runId)) {
                        return;
                    }
                    receiveSession = null;
                    receiveStatus = "Idle";
                    receiveQrRetired = TransferInlineQrState.retireReceiveQr(receiveQrRetired, "stopped");
                    if (TransferInlineQrState.shouldClearQrCache(receiveRunId, runId)) {
                        PassphraseQrView.clearCache();
                    }
                    stopReceiveWorkers();
                    receiveMetrics.markStopped();
                    host.refreshForegroundService();
                    host.log("warn", "Session stopped");
                    host.requestRender();
                });
            }

            @Override
            public void onError(Throwable error) {
                host.mainHandler().post(() -> {
                    if (!isCurrentRun(runId)) {
                        return;
                    }
                    receiveSession = null;
                    receiveStatus = "Error";
                    receiveQrRetired = TransferInlineQrState.retireReceiveQr(receiveQrRetired, "error");
                    if (TransferInlineQrState.shouldClearQrCache(receiveRunId, runId)) {
                        PassphraseQrView.clearCache();
                    }
                    stopReceiveWorkers();
                    remoteListStatus = "Failed";
                    receiveMetrics.p2pStatus = "error";
                    host.refreshForegroundService();
                    host.log("error", error.getMessage() == null ? error.toString() : error.getMessage());
                    host.requestRender();
                });
            }
        };
    }

    private void stopSession() {
        GoncBridge.Session current = receiveSession;
        if (current != null) {
            current.stop();
            receiveSession = null;
        }
        // Stopping already cancelled the Nearby transfer on both devices.
        nearbyTransferId = null;
        nearbyAutoDownloadRun = 0;
        receiveQrRetired = TransferInlineQrState.retireReceiveQr(receiveQrRetired, "stopped");
        PassphraseQrView.clearCache();
        if (receiveDownload != null) {
            receiveDownload.stop();
        }
        if (remoteListSession != null) {
            remoteListSession.stop();
            remoteListSession = null;
        }
        remoteListStatus = "Stopped";
        downloadStatus = "Stopped";
        downloadBytesPerSecond = 0;
        receiveMetrics.inBps = 0;
        receiveMetrics.outBps = 0;
        receiveMetrics.lastTrafficMs = 0;
        receiveStatus = "Idle";
        receiveMetrics.markStopped();
        host.refreshForegroundService();
        host.log("warn", "Receive stop requested");
        host.requestRender();
    }

    private void loadRemoteFiles(String endpoint, long runId) {
        loadRemoteFiles(endpoint, runId, "", true, true);
    }

    private void refreshRemoteFiles(String subPath) {
        if (receiveEndpoint == null || !receiveEndpoint.startsWith("http://")) {
            remoteListStatus = "Waiting for peer";
            host.toast(R.string.toast_peer_not_connected);
            host.requestRender();
            return;
        }
        if (!"connected".equals(receiveConnectionState())) {
            remoteListStatus = "Waiting for peer";
            host.toast(R.string.toast_peer_not_connected);
            host.requestRender();
            return;
        }
        loadRemoteFiles(receiveEndpoint, receiveRunId, subPath, true, false);
    }

    private void loadRemoteFiles(String endpoint, long runId, String subPath, boolean clearSelection, boolean replaceAll) {
        if (endpoint == null || !endpoint.startsWith("http://")) {
            return;
        }
        if (remoteListSession != null) {
            remoteListSession.stop();
        }
        String targetPath = normalizeRemotePath(subPath);
        receiveEndpoint = endpoint;
        remoteListStatus = "Fetching " + displayRemotePath(targetPath);
        remoteCurrentPath = targetPath;
        remoteCurrentPathMissing = false;
        if (replaceAll) {
            remoteFiles.clear();
            invalidateRemoteFilesCache(true);
            remoteFileCount = 0;
            remoteDirCount = 0;
            remoteTotalBytes = 0;
        }
        if (clearSelection) {
            selectedRemotePaths.clear();
            excludedRemotePaths.clear();
        }
        remoteListSession = HttpReceiver.startList(endpoint, targetPath, new HttpReceiver.ListCallback() {
            @Override
            public void onList(List<HttpReceiver.RemoteFile> files, int fileCount, int dirCount, long totalBytes, boolean missing) {
                host.mainHandler().post(() -> {
                    if (!isCurrentRun(runId)) {
                        return;
                    }
                    remoteListSession = null;
                    remoteCurrentPathMissing = missing && !targetPath.isEmpty();
                    if (replaceAll) {
                        remoteFiles.clear();
                        remoteFiles.addAll(files);
                        invalidateRemoteFilesCache(true);
                    } else {
                        List<String> refreshedPaths = new ArrayList<>();
                        refreshedPaths.add(targetPath);
                        mergeRemoteFiles(refreshedPaths, files);
                    }
                    recalculateRemoteFileSummary();
                    remoteListStatus = remoteCurrentPathMissing ? "Remote path missing" : (files.isEmpty() ? "No remote files" : (replaceAll ? "Remote list ready" : "Remote list refreshed"));
                    host.refreshForegroundService();
                    if (remoteCurrentPathMissing) {
                        host.log("warn", "Remote path missing " + displayRemotePath(targetPath));
                    } else {
                        host.log("info", "Remote list ready " + displayRemotePath(targetPath) + ": " + fileCount + " file(s), " + dirCount + " folder(s), " + formatBytes(totalBytes));
                    }
                    host.requestRender();
                    refreshReceivedTargets(runId, targetPath);
                    if (replaceAll && nearbyAutoDownloadRun == runId) {
                        nearbyAutoDownloadRun = 0;
                        startNearbyDownload();
                    }
                });
            }

            @Override
            public void onError(Throwable error) {
                host.mainHandler().post(() -> {
                    if (!isCurrentRun(runId)) {
                        return;
                    }
                    remoteListSession = null;
                    remoteListStatus = "Remote list failed";
                    host.refreshForegroundService();
                    host.log("error", error.getMessage() == null ? error.toString() : error.getMessage());
                    host.toast(R.string.toast_remote_refresh_failed);
                    if (nearbyAutoDownloadRun == runId) {
                        failNearby("could not read the file list");
                    }
                    host.requestRender();
                });
            }
        });
        host.refreshForegroundService();
        host.requestRender();
    }

    private void mergeRemoteFiles(List<String> refreshedPaths, List<HttpReceiver.RemoteFile> freshFiles) {
        Map<String, HttpReceiver.RemoteFile> merged = new LinkedHashMap<>();
        for (HttpReceiver.RemoteFile file : remoteFiles) {
            String path = normalizeRemotePath(file.path);
            if (!isUnderAnyRefreshPath(path, refreshedPaths)) {
                merged.put(path, file);
            }
        }
        for (HttpReceiver.RemoteFile file : freshFiles) {
            merged.put(normalizeRemotePath(file.path), file);
        }
        remoteFiles.clear();
        remoteFiles.addAll(merged.values());
        invalidateRemoteFilesCache(false);
    }

    private boolean isUnderAnyRefreshPath(String path, List<String> refreshedPaths) {
        String normalized = normalizeRemotePath(path);
        if (refreshedPaths == null || refreshedPaths.isEmpty()) {
            return true;
        }
        for (String refreshPath : refreshedPaths) {
            String target = normalizeRemotePath(refreshPath);
            if (target.isEmpty() || normalized.equals(target) || normalized.startsWith(target + "/")) {
                return true;
            }
        }
        return false;
    }

    private void recalculateRemoteFileSummary() {
        int fileCount = 0;
        int dirCount = 0;
        long totalBytes = 0;
        for (HttpReceiver.RemoteFile file : remoteFiles) {
            if (file.isDir) {
                dirCount++;
            } else {
                fileCount++;
                totalBytes += Math.max(0, file.size);
            }
        }
        remoteFileCount = fileCount;
        remoteDirCount = dirCount;
        remoteTotalBytes = totalBytes;
    }

    private void refreshAndStartDownload(List<String> paths, boolean applySelectionRules) {
        if (receiveEndpoint == null || !receiveEndpoint.startsWith("http://")) {
            remoteListStatus = "Waiting for peer";
            host.toast(R.string.toast_peer_not_connected);
            host.requestRender();
            return;
        }
        if (!"connected".equals(receiveConnectionState())) {
            remoteListStatus = "Waiting for peer";
            host.toast(R.string.toast_peer_not_connected);
            host.requestRender();
            return;
        }
        if (paths == null || paths.isEmpty()) {
            host.toast(R.string.toast_select_download_files);
            return;
        }
        if (!ensureDefaultSavePermission()) {
            return;
        }
        if (!hasCurrentDirectoryFiles() && paths.size() == 1 && normalizeRemotePath(paths.get(0)).equals(normalizeRemotePath(remoteCurrentPath))) {
            host.toast(R.string.toast_no_remote_files);
            return;
        }
        if (remoteListSession != null) {
            remoteListSession.stop();
        }
        List<String> normalizedPaths = new ArrayList<>();
        for (String path : paths) {
            normalizedPaths.add(normalizeRemotePath(path));
        }
        remoteListStatus = "Refreshing remote file list";
        downloadStatus = "Preparing download";
        remoteListSession = HttpReceiver.startList(receiveEndpoint, normalizedPaths, new HttpReceiver.ListCallback() {
            @Override
            public void onList(List<HttpReceiver.RemoteFile> files, int fileCount, int dirCount, long totalBytes, boolean missing) {
                host.mainHandler().post(() -> {
                    if (!isCurrentRun(receiveRunId)) {
                        return;
                    }
                    remoteListSession = null;
                    mergeRemoteFiles(normalizedPaths, files);
                    recalculateRemoteFileSummary();
                    remoteCurrentPathMissing = missing && normalizedPaths.size() == 1 && normalizeRemotePath(remoteCurrentPath).equals(normalizedPaths.get(0)) && !remoteCurrentPath.isEmpty();
                    remoteListStatus = remoteCurrentPathMissing ? "Remote path missing" : (files.isEmpty() ? "No remote files" : "Remote list refreshed");
                    host.refreshForegroundService();
                    List<HttpReceiver.RemoteFile> downloadFiles = applySelectionRules ? filterSelectedRemoteFiles(files) : files;
                    if (downloadFiles.isEmpty()) {
                        downloadStatus = "Idle";
                        host.toast(R.string.toast_no_remote_files);
                        failNearby("no files were shared");
                        host.requestRender();
                        return;
                    }
                    host.log("info", "Remote list refreshed before download: " + fileCount + " file(s), " + dirCount + " folder(s), " + formatBytes(totalBytes));
                    startReceiveDownload(receiveEndpoint, receiveRunId, downloadFiles);
                    if (receiveDownload == null) {
                        failNearby("the files could not be saved on this device");
                    }
                    host.requestRender();
                });
            }

            @Override
            public void onError(Throwable error) {
                host.mainHandler().post(() -> {
                    if (!isCurrentRun(receiveRunId)) {
                        return;
                    }
                    remoteListSession = null;
                    remoteListStatus = "Remote refresh failed";
                    downloadStatus = "Idle";
                    failNearby("could not read the file list");
                    host.refreshForegroundService();
                    host.log("error", error.getMessage() == null ? error.toString() : error.getMessage());
                    host.toast(R.string.toast_remote_refresh_failed);
                    host.requestRender();
                });
            }
        });
        host.refreshForegroundService();
        host.requestRender();
    }

    private void startReceiveDownload(String endpoint, long runId, List<HttpReceiver.RemoteFile> files) {
        if (endpoint == null || !endpoint.startsWith("http://")) {
            return;
        }
        if (files == null || files.isEmpty()) {
            host.toast(R.string.toast_select_download_files);
            return;
        }
        if (!ensureDefaultSavePermission()) {
            return;
        }
        if (receiveDownload != null || completionRefresh.isPending()) {
            return;
        }
        receiveEndpoint = endpoint;
        downloadStatus = "Preparing download";
        downloadDoneFiles = 0;
        downloadTotalFiles = 0;
        downloadDoneBytes = 0;
        downloadTotalBytes = 0;
        downloadNetworkBytes = 0;
        downloadBytesPerSecond = 0;
        downloadSkippedFiles = 0;
        downloadResumedFiles = 0;
        downloadFailedFiles = 0;
        downloadStartedAtMs = System.currentTimeMillis();
        downloadFinishedAtMs = 0;
        long downloadId = ++receiveDownloadId;
        DownloadTerminalHolder terminal = new DownloadTerminalHolder();
        HttpReceiver.Session startedDownload = HttpReceiver.start(context(), endpoint, saveTreeUri, files, resumeDownloads, new HttpReceiver.Callback() {
            @Override
            public void onDiagnostic(String message) {
                host.mainHandler().post(() -> {
                    if (!shutdown && isCurrentRun(runId) && receiveDownloadId == downloadId) {
                        host.log("info", message);
                    }
                });
            }

            @Override
            public void onProgress(int doneFiles, int totalFiles, long doneBytes, long totalBytes, long networkBytes, double bytesPerSecond, String current) {
                queueDownloadProgress(runId, doneFiles, totalFiles, doneBytes, totalBytes, networkBytes, bytesPerSecond, current);
            }

            @Override
            public void onComplete(int totalFiles, long doneBytes, long totalBytes, long networkBytes, int skippedFiles, int resumedFiles, List<HttpReceiver.DownloadFailure> failures) {
                terminal.result = DownloadTerminalResult.completed(
                        totalFiles, doneBytes, totalBytes, networkBytes,
                        skippedFiles, resumedFiles, failures);
            }

            @Override
            public void onError(Throwable error) {
                terminal.result = DownloadTerminalResult.failed(error);
            }
        });
        receiveDownload = startedDownload;
        startedDownload.onTerminated(() -> host.mainHandler().post(
                () -> finishReceiveDownload(runId, downloadId, terminal.result)));
        host.refreshForegroundService();
    }

    private void finishReceiveDownload(
            long runId, long downloadId, DownloadTerminalResult result) {
        if (!isCurrentRun(runId) || shutdown
                || !ReceivedFileActionState.shouldBeginTerminalRefresh(
                receiveDownloadId, downloadId, receiveDownload != null,
                completionRefresh.isPending())) {
            return;
        }
        long completionRefreshToken = completionRefresh.begin();
        receiveDownload = null;
        synchronized (downloadProgressLock) {
            pendingDownloadProgress = null;
            downloadProgressApplyPending = false;
        }
        downloadBytesPerSecond = 0;
        downloadFinishedAtMs = System.currentTimeMillis();
        receiveMetrics.inBps = 0;
        receiveMetrics.outBps = 0;
        receiveMetrics.lastTrafficMs = 0;

        if (result == null) {
            downloadStatus = "Stopped";
            host.log("warn", "Receive download stopped");
        } else if (result.error != null) {
            downloadStatus = "Receive failed";
            host.log("error", result.error.getMessage() == null
                    ? result.error.toString() : result.error.getMessage());
        } else {
            downloadDoneFiles = result.totalFiles;
            downloadTotalFiles = result.totalFiles;
            downloadDoneBytes = result.doneBytes;
            downloadTotalBytes = result.totalBytes;
            downloadNetworkBytes = result.networkBytes;
            downloadSkippedFiles = result.skippedFiles;
            downloadResumedFiles = result.resumedFiles;
            int failedFiles = result.failures.size();
            downloadFailedFiles = failedFiles;
            downloadStatus = failedFiles > 0
                    ? "Receive complete with failures" : "Receive complete";
            if (failedFiles > 0) {
                host.log("error", "Receive completed with " + failedFiles
                        + " failed file(s): " + result.totalFiles + " total, "
                        + HttpReceiver.formatBytes(result.doneBytes) + " / "
                        + HttpReceiver.formatBytes(result.totalBytes)
                        + ", skipped " + result.skippedFiles
                        + ", resumed " + result.resumedFiles);
                for (HttpReceiver.DownloadFailure failure : result.failures) {
                    host.log("error", "Receive failed: " + failure.path
                            + " - " + failure.message);
                }
            } else {
                host.log("info", "Receive complete: " + result.totalFiles
                        + " file(s), " + HttpReceiver.formatBytes(result.totalBytes)
                        + ", skipped " + result.skippedFiles
                        + ", resumed " + result.resumedFiles);
            }
        }
        refreshReceivedTargets(runId, remoteCurrentPath, completionRefreshToken);
        if (nearbyTransferId != null) {
            String id = nearbyTransferId;
            boolean ok = result != null && result.error == null && result.failures.isEmpty();
            String message = "";
            if (result == null) {
                message = "the recipient stopped the download";
            } else if (result.error != null) {
                message = result.error.getMessage() == null ? result.error.toString() : result.error.getMessage();
            } else if (!result.failures.isEmpty()) {
                message = result.failures.size() + " file(s) could not be saved";
            }
            nearbyTransferId = null;
            nearbyAutoDownloadRun = 0;
            endNearbySession();
            if (nearby != null) {
                nearby.finishReceive(id, ok, message);
            }
        }
        host.refreshForegroundService();
        host.requestRender();
    }

    private void queueDownloadProgress(long runId, int doneFiles, int totalFiles, long doneBytes, long totalBytes, long networkBytes, double bytesPerSecond, String current) {
        synchronized (downloadProgressLock) {
            pendingDownloadProgress = new DownloadProgressSnapshot(runId, doneFiles, totalFiles, doneBytes, totalBytes, networkBytes, bytesPerSecond, current);
            if (downloadProgressApplyPending) {
                return;
            }
            downloadProgressApplyPending = true;
        }
        host.mainHandler().post(this::applyLatestDownloadProgress);
    }

    private void applyLatestDownloadProgress() {
        DownloadProgressSnapshot progress;
        synchronized (downloadProgressLock) {
            progress = pendingDownloadProgress;
            pendingDownloadProgress = null;
            downloadProgressApplyPending = false;
        }
        if (progress == null || !isCurrentRun(progress.runId) || receiveDownload == null) {
            return;
        }
        downloadDoneFiles = progress.doneFiles;
        downloadTotalFiles = progress.totalFiles;
        downloadDoneBytes = progress.doneBytes;
        downloadTotalBytes = progress.totalBytes;
        downloadNetworkBytes = progress.networkBytes;
        downloadBytesPerSecond = progress.bytesPerSecond;
        receiveMetrics.inBps = progress.bytesPerSecond;
        receiveMetrics.lastTrafficMs = System.currentTimeMillis();
        downloadStatus = progress.current == null || progress.current.trim().isEmpty() ? "Preparing download" : "Receiving " + progress.current;
        renderDownloadProgress();
        host.refreshForegroundService();
    }

    private boolean ensureDefaultSavePermission() {
        if (saveTreeUri != null) {
            return true;
        }
        return host.ensureLegacyStoragePermission();
    }

    private void stopReceiveDownload() {
        if (receiveDownload != null) {
            receiveDownload.stop();
        }
        synchronized (downloadProgressLock) {
            pendingDownloadProgress = null;
            downloadProgressApplyPending = false;
        }
        downloadStatus = "Stopping";
        downloadBytesPerSecond = 0;
        receiveMetrics.inBps = 0;
        receiveMetrics.outBps = 0;
        receiveMetrics.lastTrafficMs = 0;
        host.refreshForegroundService();
        host.log("warn", "Receive download stop requested");
        host.requestRender();
    }

    private void stopReceiveWorkers() {
        if (remoteListSession != null) {
            remoteListSession.stop();
            remoteListSession = null;
        }
        if (receiveDownload != null) {
            receiveDownload.stop();
        }
        downloadBytesPerSecond = 0;
        receiveMetrics.inBps = 0;
        receiveMetrics.outBps = 0;
        receiveMetrics.lastTrafficMs = 0;
    }

    // --- download progress rendering -------------------------------------

    private void renderDownloadProgress() {
        if (host.isAutoRenderPaused()) {
            return;
        }
        long now = System.currentTimeMillis();
        long elapsed = now - lastDownloadProgressRenderMs;
        if (elapsed >= 350) {
            lastDownloadProgressRenderMs = now;
            updateDownloadProgressViews();
            return;
        }
        if (downloadProgressRenderPending) {
            return;
        }
        downloadProgressRenderPending = true;
        host.mainHandler().postDelayed(() -> {
            downloadProgressRenderPending = false;
            if (receiveDownload == null || host.isAutoRenderPaused()) {
                return;
            }
            lastDownloadProgressRenderMs = System.currentTimeMillis();
            updateDownloadProgressViews();
        }, Math.max(50, 350 - elapsed));
    }

    private void updateDownloadProgressViews() {
        long total = Math.max(downloadTotalBytes, 0);
        long done = Math.max(downloadDoneBytes, 0);
        if (downloadStatusView != null) {
            downloadStatusView.setText(displayDownloadStatus(downloadStatus));
        }
        if (downloadDetailView != null) {
            downloadDetailView.setText(downloadProgressDetail(done, total));
        }
        if (downloadProgressBar != null) {
            downloadProgressBar.setProgress(progressValue(done, total));
        }
        if (downloadSummaryView != null) {
            downloadSummaryView.setText(downloadProgressSummary(done, total));
        }
    }

    private String downloadProgressDetail(long done, long total) {
        String detailText = string(R.string.progress_detail, formatPercent(done, total), downloadDoneFiles, downloadTotalFiles, formatBytes(done), formatBytes(total));
        if (downloadSkippedFiles > 0 || downloadResumedFiles > 0) {
            detailText = string(R.string.progress_detail_extra, detailText, downloadSkippedFiles, downloadResumedFiles);
        }
        if (downloadFailedFiles > 0) {
            detailText = string(R.string.progress_detail_failed_extra, detailText, downloadFailedFiles);
        }
        return detailText;
    }

    private String downloadProgressSummary(long done, long total) {
        if ("Receive complete with failures".equals(downloadStatus)) {
            return string(R.string.progress_completed_with_failures_summary,
                    downloadFailedFiles,
                    formatDuration(downloadElapsedSeconds()),
                    formatRate(downloadAverageBytesPerSecond()));
        }
        if ("Receive complete".equals(downloadStatus)) {
            return string(R.string.progress_completed_summary,
                    formatDuration(downloadElapsedSeconds()),
                    formatRate(downloadAverageBytesPerSecond()));
        }
        if ("Stopped".equals(downloadStatus)) {
            return string(R.string.progress_stopped_summary, formatDuration(downloadElapsedSeconds()));
        }
        double speedValue = currentDownloadSpeed();
        String speedText = string(R.string.progress_speed, formatRate(speedValue));
        String remaining = formatRemaining(done, total, speedValue);
        if (!remaining.isEmpty()) {
            speedText = speedText + "  |  " + remaining;
        }
        return speedText;
    }

    private long downloadElapsedSeconds() {
        if (downloadStartedAtMs <= 0) {
            return 0;
        }
        long end = downloadFinishedAtMs > 0 ? downloadFinishedAtMs : System.currentTimeMillis();
        return Math.max(0, (end - downloadStartedAtMs + 999) / 1000);
    }

    private double downloadAverageBytesPerSecond() {
        long elapsedMs;
        if (downloadStartedAtMs <= 0 || downloadFinishedAtMs <= downloadStartedAtMs) {
            elapsedMs = Math.max(1, downloadElapsedSeconds() * 1000);
        } else {
            elapsedMs = downloadFinishedAtMs - downloadStartedAtMs;
        }
        return Math.max(0, downloadNetworkBytes * 1000.0 / elapsedMs);
    }

    private String formatRemaining(long done, long total, double bytesPerSecond) {
        if (total <= 0 || done >= total || receiveDownload == null) {
            return "";
        }
        if (bytesPerSecond <= 1) {
            return string(R.string.progress_remaining_estimating);
        }
        long seconds = Math.max(1, (long) Math.ceil((total - done) / bytesPerSecond));
        return string(R.string.progress_remaining, formatDuration(seconds));
    }

    private boolean isCurrentRun(long runId) {
        return receiveRunId == runId;
    }

    private boolean isActiveRun(long runId) {
        return receiveRunId == runId && receiveSession != null;
    }

    // --- delegates to shared services ------------------------------------

    private Context context() {
        return host.context();
    }

    private String string(int resId) {
        return host.context().getString(resId);
    }

    private String string(int resId, Object... args) {
        return host.context().getString(resId, args);
    }

    private String displayStatus(TransferMetrics metrics) {
        return host.ui().displayStatus(metrics);
    }

    private String routeLabel(String mode) {
        return host.ui().routeLabel(mode);
    }

    private String appendRoute(String label, String route) {
        return host.ui().appendRoute(label, route);
    }

    private int dp(int value) {
        return host.ui().dp(value);
    }

    private int ink() {
        return host.ui().ink();
    }

    private int muted() {
        return host.ui().muted();
    }

    private android.graphics.drawable.GradientDrawable rounded(int color, int radius, int strokeColor, int strokeWidthDp) {
        return host.ui().rounded(color, radius, strokeColor, strokeWidthDp);
    }

    private LinearLayout card() {
        return host.ui().card();
    }

    private LinearLayout row() {
        return host.ui().row();
    }

    private LinearLayout column() {
        return host.ui().column();
    }

    private LinearLayout.LayoutParams blockParams() {
        return host.ui().blockParams();
    }

    private LinearLayout.LayoutParams blockParams(int topMargin) {
        return host.ui().blockParams(topMargin);
    }

    private LinearLayout.LayoutParams dividerParams(int topMargin) {
        return host.ui().dividerParams(topMargin);
    }

    private LinearLayout.LayoutParams actionParams() {
        return host.ui().actionParams();
    }

    private LinearLayout.LayoutParams actionParams(int height) {
        return host.ui().actionParams(height);
    }

    private TextView text(String value, int sp, int color, int style) {
        return host.ui().text(value, sp, color, style);
    }

    private TextView sectionTitle(String title) {
        return host.ui().sectionTitle(title);
    }

    private View sectionBoundaryTitle(String title, boolean separated) {
        return host.ui().sectionBoundaryTitle(title, separated);
    }

    private View sectionDivider() {
        return host.ui().sectionDivider();
    }

    private Button primaryButton(String label) {
        return host.ui().primaryButton(label);
    }

    private Button outlineButton(String label) {
        return host.ui().outlineButton(label);
    }

    private Button dangerButton(String label) {
        return host.ui().dangerButton(label);
    }

    private Button warningButton(String label) {
        return host.ui().warningButton(label);
    }

    private Button secondaryButton(String label) {
        return host.ui().secondaryButton(label);
    }

    private Button quietTouchButton(String label) {
        return host.ui().quietTouchButton(label);
    }

    private Button segmentedButton(String label, boolean active) {
        return host.ui().segmentedButton(label, active);
    }

    private void setControlEnabled(View view, boolean enabled) {
        host.ui().setControlEnabled(view, enabled);
    }

    private String formatBytes(long value) {
        return host.ui().formatBytes(value);
    }

    private String formatRate(double bytesPerSecond) {
        return host.ui().formatRate(bytesPerSecond);
    }

    private String formatPercent(long done, long total) {
        return host.ui().formatPercent(done, total);
    }

    private int progressValue(long done, long total) {
        return host.ui().progressValue(done, total);
    }

    private String formatDuration(long seconds) {
        return host.ui().formatDuration(seconds);
    }

    private String formatTimestamp(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis)
                .atZone(ZoneId.systemDefault())
                .format(TIMESTAMP_FORMATTER);
    }

    private static final class SelectionSummary {
        int files;
        long bytes;
    }

    private static final class DownloadProgressSnapshot {
        final long runId;
        final int doneFiles;
        final int totalFiles;
        final long doneBytes;
        final long totalBytes;
        final long networkBytes;
        final double bytesPerSecond;
        final String current;

        DownloadProgressSnapshot(long runId, int doneFiles, int totalFiles, long doneBytes, long totalBytes, long networkBytes, double bytesPerSecond, String current) {
            this.runId = runId;
            this.doneFiles = doneFiles;
            this.totalFiles = totalFiles;
            this.doneBytes = doneBytes;
            this.totalBytes = totalBytes;
            this.networkBytes = networkBytes;
            this.bytesPerSecond = bytesPerSecond;
            this.current = current;
        }
    }

    private static final class DownloadTerminalResult {
        final int totalFiles;
        final long doneBytes;
        final long totalBytes;
        final long networkBytes;
        final int skippedFiles;
        final int resumedFiles;
        final List<HttpReceiver.DownloadFailure> failures;
        final Throwable error;

        private DownloadTerminalResult(
                int totalFiles,
                long doneBytes,
                long totalBytes,
                long networkBytes,
                int skippedFiles,
                int resumedFiles,
                List<HttpReceiver.DownloadFailure> failures,
                Throwable error) {
            this.totalFiles = totalFiles;
            this.doneBytes = doneBytes;
            this.totalBytes = totalBytes;
            this.networkBytes = networkBytes;
            this.skippedFiles = skippedFiles;
            this.resumedFiles = resumedFiles;
            this.failures = failures == null
                    ? Collections.emptyList() : new ArrayList<>(failures);
            this.error = error;
        }

        static DownloadTerminalResult completed(
                int totalFiles,
                long doneBytes,
                long totalBytes,
                long networkBytes,
                int skippedFiles,
                int resumedFiles,
                List<HttpReceiver.DownloadFailure> failures) {
            return new DownloadTerminalResult(
                    totalFiles, doneBytes, totalBytes, networkBytes,
                    skippedFiles, resumedFiles, failures, null);
        }

        static DownloadTerminalResult failed(Throwable error) {
            return new DownloadTerminalResult(
                    0, 0, 0, 0, 0, 0, Collections.emptyList(), error);
        }
    }

    private static final class DownloadTerminalHolder {
        volatile DownloadTerminalResult result;
    }
}
