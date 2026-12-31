package httpdownload

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"context"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/klauspost/compress/zstd"
	"github.com/threatexpert/gonc/v2/httpfileshare"
	"github.com/zeebo/blake3"
)

type FileInfo struct {
	Mode       *uint32 `json:"mode,omitempty"`
	LinkTarget string  `json:"link_target,omitempty"`
	action     httpfileshare.ReceiveAction
	Name       string    `json:"name"`
	IsDir      bool      `json:"is_dir"`
	ModTime    time.Time `json:"mod_time"`
	Size       int64     `json:"size"`
	Path       string    `json:"path"`
}

type Config struct {
	ServerURL    string
	SubPath      string
	SaveDir      string
	IncludePaths []string
	ExcludePaths []string
	CachedFiles  []FileInfo
	Concurrency  int
	Resume       bool
	// Zero preserves continuous retry for ordinary receive tasks. Comparison
	// batches use a finite limit so one failed file cannot occupy a worker forever.
	MaxAttempts int
}

type Event struct {
	CheckStage   string `json:"checkStage,omitempty"`
	CheckedBytes int64  `json:"checkedBytes,omitempty"`
	CheckTotal   int64  `json:"checkTotal,omitempty"`

	Type             string `json:"type"`
	Level            string `json:"level"`
	Message          string `json:"message"`
	Time             string `json:"time"`
	ClientTaskID     int64  `json:"clientTaskId,omitempty"`
	TotalFiles       int64  `json:"totalFiles,omitempty"`
	DoneFiles        int64  `json:"doneFiles,omitempty"`
	TotalDirs        int64  `json:"totalDirs,omitempty"`
	DoneDirs         int64  `json:"doneDirs,omitempty"`
	SkippedFiles     int64  `json:"skippedFiles,omitempty"`
	ResumedFiles     int64  `json:"resumedFiles,omitempty"`
	FailedFiles      int64  `json:"failedFiles,omitempty"`
	TotalBytes       int64  `json:"totalBytes,omitempty"`
	DoneBytes        int64  `json:"doneBytes,omitempty"`
	BytesPerSecond   int64  `json:"bytesPerSecond,omitempty"`
	CurrentFile      string `json:"currentFile,omitempty"`
	RemoteServerURL  string `json:"remoteServerUrl,omitempty"`
	RemoteServerPath string `json:"remoteServerPath,omitempty"`
}

type Sink func(Event)

type progress struct {
	totalFiles     atomic.Int64
	doneFiles      atomic.Int64
	totalDirs      atomic.Int64
	doneDirs       atomic.Int64
	skippedFiles   atomic.Int64
	resumedFiles   atomic.Int64
	failedFiles    atomic.Int64
	totalBytes     atomic.Int64
	doneBytes      atomic.Int64
	intervalBytes  atomic.Int64
	lastSpeedNanos atomic.Int64
	lastEmitNanos  atomic.Int64
}

type Downloader struct {
	cfg       Config
	root      string
	files     []FileInfo
	progress  *progress
	countedMu sync.Mutex
	counted   map[string]int64
}

type httpStatusError struct {
	status string
	path   string
}

func (e httpStatusError) Error() string {
	return fmt.Sprintf("server returned %s for %s", e.status, e.path)
}

var (
	errLocalWrite          = errors.New("cannot update local file")
	errManifestUnsupported = errors.New("BLAKE3 manifest unsupported")
	errManifestRead        = errors.New("sender failed to read file during verification")
	errRangeUnsupported    = errors.New("range repair unsupported")
	errUnsupportedEncoding = errors.New("unsupported content encoding")
)

const (
	manifestAlgo             = "blake3"
	defaultManifestBlockSize = int64(8 * 1024 * 1024)
	minManifestBlockSize     = int64(64 * 1024)
	maxManifestBlockSize     = int64(64 * 1024 * 1024)
	maxRepairRangeCount      = 128
)

var receiverHTTPClient = newDirectHTTPClient()

func newDirectHTTPClient() *http.Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	return &http.Client{Transport: transport}
}

func New(cfg Config) (*Downloader, error) {
	if cfg.ServerURL == "" {
		return nil, errors.New("local HTTP URL is not ready")
	}
	if cfg.SaveDir == "" {
		return nil, errors.New("select a save directory")
	}
	if cfg.Concurrency <= 0 {
		cfg.Concurrency = 4
	}
	root, err := filepath.Abs(cfg.SaveDir)
	if err != nil {
		return nil, err
	}
	cfg.SaveDir = root
	return &Downloader{
		cfg:  cfg,
		root: root,
		progress: &progress{
			lastSpeedNanos: atomic.Int64{},
		},
		counted: make(map[string]int64),
	}, nil
}

func List(ctx context.Context, serverURL, subPath string) ([]FileInfo, error) {
	reqURL, err := resolveURL(serverURL, subPath)
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, reqURL, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Accept-Encoding", "zstd, gzip")

	resp, err := receiverHTTPClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("server returned %s for file list", resp.Status)
	}

	reader, closeReader, err := responseReader(resp)
	if err != nil {
		return nil, err
	}
	if closeReader != nil {
		defer closeReader()
	}

	var files []FileInfo
	scanner := bufio.NewScanner(reader)
	scanner.Buffer(make([]byte, 64*1024), 8*1024*1024)
	for scanner.Scan() {
		var item FileInfo
		if err := json.Unmarshal(scanner.Bytes(), &item); err != nil {
			continue
		}
		files = append(files, item)
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	if len(files) == 0 {
		if file, ok := singleFileFromHeaders(resp); ok {
			return []FileInfo{file}, nil
		}
	}
	return files, nil
}

func (d *Downloader) Start(ctx context.Context, sink Sink) error {
	var files []FileInfo
	if len(d.cfg.CachedFiles) > 0 {
		emit(sink, "status", "info", "using selected remote file list")
		files = append([]FileInfo(nil), d.cfg.CachedFiles...)
	} else {
		emit(sink, "status", "info", "fetching remote file list")
		var err error
		files, err = d.fetchListWithRetry(ctx, sink)
		if err != nil {
			return err
		}
	}
	if err := os.MkdirAll(d.root, 0755); err != nil {
		return err
	}
	var err error
	files, err = planLinks(ctx, d.root, files, normalizePathSet(d.cfg.IncludePaths), func(ctx context.Context, name string) ([]FileInfo, error) { return List(ctx, d.cfg.ServerURL, name) }, func(p string, err error) { emit(sink, "log", "warn", fmt.Sprintf("Skipping %s: %v", p, err)) })
	if err != nil {
		return err
	}
	files = filterFiles(files, d.cfg.IncludePaths, d.cfg.ExcludePaths)
	files = dropRootDirectoryEntries(files)
	d.files = files
	for _, file := range files {
		if file.IsDir {
			d.progress.totalDirs.Add(1)
		} else {
			d.progress.totalFiles.Add(1)
			if !file.PreserveLink() && file.Size > 0 {
				d.progress.totalBytes.Add(file.Size)
			}
		}
	}
	d.progress.lastSpeedNanos.Store(time.Now().UnixNano())
	emitProgress(sink, d.progress, "", true)

	queue := make(chan FileInfo, d.cfg.Concurrency*2)
	var wg sync.WaitGroup
	var workerErrMu sync.Mutex
	var workerErr error
	setWorkerErr := func(err error) {
		if err == nil || errors.Is(err, context.Canceled) {
			return
		}
		workerErrMu.Lock()
		defer workerErrMu.Unlock()
		if workerErr == nil {
			workerErr = err
		}
	}

	for i := 0; i < d.cfg.Concurrency; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for file := range queue {
				if ctx.Err() != nil {
					return
				}
				if err := d.downloadWithRetry(ctx, receiverHTTPClient, file, sink); err != nil {
					if !file.IsDir {
						d.progress.failedFiles.Add(1)
					}
					setWorkerErr(err)
					emitProgress(sink, d.progress, file.Path, true)
					continue
				}
				if file.IsDir {
					d.progress.doneDirs.Add(1)
				} else {
					d.progress.doneFiles.Add(1)
				}
				emitProgress(sink, d.progress, file.Path, false)
			}
		}()
	}

	// Materialize directories before writing any child, especially when replacing
	// an older link at the same path.
	var modeDirs []FileInfo
	for _, file := range files {
		if file.IsDir && !file.PreserveLink() {
			if err := d.downloadWithRetry(ctx, receiverHTTPClient, file, sink); err != nil {
				setWorkerErr(err)
			} else if file.Mode != nil {
				modeDirs = append(modeDirs, file)
			} else {
				d.progress.doneDirs.Add(1)
			}
		}
	}
	for _, file := range files {
		if file.IsDir && !file.PreserveLink() {
			continue
		}
		select {
		case <-ctx.Done():
			close(queue)
			wg.Wait()
			return ctx.Err()
		case queue <- file:
		}
	}
	close(queue)
	wg.Wait()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	// Descendants must be finalized before a parent can lose traversal rights.
	sort.Slice(modeDirs, func(i, j int) bool { return modeDirs[i].Path > modeDirs[j].Path })
	for _, file := range modeDirs {
		if err := ctx.Err(); err != nil {
			return err
		}
		full, err := d.localPath(file)
		if err == nil {
			err = checkParents(d.root, full)
		}
		if err == nil {
			err = httpfileshare.ApplyPermissions(d.root, full, file.Mode, true)
		}
		if err != nil {
			setWorkerErr(err)
			emit(sink, "log", "error", err.Error())
			continue
		}
		d.progress.doneDirs.Add(1)
	}
	workerErrMu.Lock()
	finalErr := workerErr
	workerErrMu.Unlock()
	emitProgress(sink, d.progress, "", true)
	if finalErr != nil {
		emit(sink, "status", "error", fmt.Sprintf("download finished with %d failed files", d.progress.failedFiles.Load()))
		return finalErr
	}
	emit(sink, "status", "info", "download complete")
	return nil
}

func (d *Downloader) fetchListWithRetry(ctx context.Context, sink Sink) ([]FileInfo, error) {
	attempt := 0
	for {
		files, err := List(ctx, d.cfg.ServerURL, d.cfg.SubPath)
		if err == nil {
			if attempt > 0 {
				emit(sink, "status", "info", "remote file list is available again")
			}
			return files, nil
		}
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		attempt++
		emit(sink, "log", "warn", fmt.Sprintf("remote file list is unavailable, retrying: %v", err))
		emitProgress(sink, d.progress, "", true)
		if err := waitRetry(ctx, attempt); err != nil {
			return nil, err
		}
	}
}

func (d *Downloader) downloadWithRetry(ctx context.Context, client *http.Client, file FileInfo, sink Sink) error {
	if file.Unavailable() {
		return fmt.Errorf("%s: link target unavailable", file.Path)
	}
	if file.IsDir || file.PreserveLink() {
		return d.downloadOne(ctx, client, file, sink)
	}
	attempt := 0
	for {
		err := d.downloadOne(ctx, client, file, sink)
		if err == nil {
			if attempt > 0 {
				emit(sink, "status", "info", fmt.Sprintf("resumed %s", file.Path))
			}
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		var statusErr httpStatusError
		if errors.As(err, &statusErr) || errors.Is(err, errLocalConflict) || errors.Is(err, errLocalWrite) {
			emit(sink, "log", "error", fmt.Sprintf("download failed for %s: %v", file.Path, err))
			return err
		}
		attempt++
		if d.cfg.MaxAttempts > 0 && attempt >= d.cfg.MaxAttempts {
			return err
		}
		emit(sink, "log", "warn", fmt.Sprintf("download interrupted for %s, retrying: %v", file.Path, err))
		emitProgress(sink, d.progress, file.Path, true)
		if err := waitRetry(ctx, attempt); err != nil {
			return err
		}
	}
}

func waitRetry(ctx context.Context, attempt int) error {
	delay := time.Duration(attempt) * time.Second
	if delay > 5*time.Second {
		delay = 5 * time.Second
	}
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

func (d *Downloader) downloadOne(ctx context.Context, client *http.Client, file FileInfo, sink Sink) (result error) {
	localPath, err := d.localPath(file)
	if err != nil {
		return err
	}
	if err := checkParents(d.root, localPath); err != nil {
		return err
	}
	info, statErr := os.Lstat(localPath)
	if statErr != nil && !os.IsNotExist(statErr) {
		return statErr
	}
	if file.PreserveLink() {
		return d.receiveLink(ctx, client, file, localPath, info, sink)
	}
	if !file.IsDir && file.Mode != nil {
		defer func() {
			if result == nil {
				if err := httpfileshare.ApplyPermissions(d.root, localPath, file.Mode, false); err != nil {
					result = fmt.Errorf("%w: %w", errLocalWrite, err)
				}
			}
		}()
	}
	if info != nil && info.Mode()&os.ModeSymlink != 0 {
		if file.IsDir {
			if err := os.Remove(localPath); err != nil {
				return err
			}
		} else {
			return d.contentOverLink(ctx, client, file, localPath, sink)
		}
	} else if info != nil && (file.IsDir != info.IsDir() || !info.IsDir() && !info.Mode().IsRegular()) {
		return fmt.Errorf("%w: %s", errLocalConflict, localPath)
	}
	if file.IsDir {
		return os.MkdirAll(localPath, 0755)
	}

	localExists := info != nil
	var localSize int64
	var localModTime time.Time
	if localExists {
		localSize = info.Size()
		localModTime = info.ModTime()
	}

	downloadURL, err := resolveURL(d.cfg.ServerURL, file.Path)
	if err != nil {
		return err
	}

	if localExists && localSize == file.Size && !file.ModTime.IsZero() && localModTime.Equal(file.ModTime) && (d.cfg.Resume || httpfileshare.PermissionsDiffer(file.Mode, info.Mode())) {
		d.setFileProgress(file.Path, file.Size)
		d.progress.skippedFiles.Add(1)
		return nil
	}

	if d.cfg.Resume && localExists {
		check := newVerificationProgress(file.Path, sink)
		defer check.update("done", 0, 0)
		repaired, downloadedBytes, err := d.repairFile(ctx, client, downloadURL, localPath, file, localSize, sink, check)
		if errors.Is(err, errManifestUnsupported) || errors.Is(err, errManifestRead) {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			stage, reason := "full-manifest", "BLAKE3 manifest unavailable"
			if errors.Is(err, errManifestRead) {
				stage, reason = "full-read", errManifestRead.Error()
			}
			check.update(stage, 0, 0)
			emit(sink, "log", "info", fmt.Sprintf("Repair check unavailable for %s: %s; falling back to full download", file.Path, reason))
			return d.downloadFullFile(ctx, client, downloadURL, localPath, file, localSize == file.Size, sink)
		}
		if err != nil {
			return err
		}
		if repaired {
			if downloadedBytes > 0 {
				d.progress.resumedFiles.Add(1)
			} else {
				d.progress.skippedFiles.Add(1)
			}
			return nil
		}
	}

	return d.downloadFullFile(ctx, client, downloadURL, localPath, file, false, sink)
}

func (d *Downloader) downloadFullFile(ctx context.Context, client *http.Client, downloadURL, localPath string, file FileInfo, compareExisting bool, sink Sink) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, downloadURL, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept-Encoding", "zstd, gzip")

	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return httpStatusError{status: resp.Status, path: file.Path}
	}
	d.setFileProgress(file.Path, 0)

	reader, closeReader, err := responseReader(resp)
	if err != nil {
		return err
	}
	if closeReader != nil {
		defer closeReader()
	}

	// Count the body once, including any prefix verified against an old sender.
	progress := &progressWriter{writer: io.Discard, downloader: d, file: file.Path, sink: sink}
	var offset int64
	if compareExisting {
		buffered := bufio.NewReaderSize(reader, 32*1024)
		offset, err = matchingPrefix(buffered, localPath, file.Size, progress)
		if err != nil {
			return err
		}
		if offset == file.Size {
			if _, err := buffered.Peek(1); err != io.EOF {
				if err != nil {
					return err
				}
				return fmt.Errorf("download exceeds expected size %d", file.Size)
			}
			if err := setReceivedModTime(localPath, file.ModTime); err != nil {
				return err
			}
			d.progress.skippedFiles.Add(1)
			return nil
		}
		reader = buffered
	}

	if err := os.MkdirAll(filepath.Dir(localPath), 0755); err != nil {
		return fmt.Errorf("%w: %w", errLocalWrite, err)
	}
	flags := os.O_CREATE | os.O_WRONLY
	if offset == 0 {
		flags |= os.O_TRUNC
	}
	out, err := os.OpenFile(localPath, flags, 0644)
	if err != nil {
		return fmt.Errorf("%w: %w", errLocalWrite, err)
	}
	defer out.Close()
	if offset > 0 {
		if _, err := out.Seek(offset, io.SeekStart); err != nil {
			return fmt.Errorf("%w: %w", errLocalWrite, err)
		}
	}
	progress.writer = out
	copied, err := io.Copy(progress, reader)
	if err != nil {
		return err
	}
	if offset+copied != file.Size {
		return fmt.Errorf("downloaded size mismatch for %s: got %d, expected %d", file.Path, offset+copied, file.Size)
	}
	if err := setReceivedModTime(localPath, file.ModTime); err != nil {
		return err
	}
	d.setFileProgress(file.Path, file.Size)
	return nil
}

// Leave the first unequal chunk buffered so a fallback GET can finish the
// download from the same response without writing any verified prefix.
func matchingPrefix(remote *bufio.Reader, path string, size int64, progress *progressWriter) (int64, error) {
	local, err := os.Open(path)
	if err != nil {
		return 0, nil // Fall back to writing for a write-only destination.
	}
	defer local.Close()
	buf := make([]byte, remote.Size())
	var offset int64
	for offset < size {
		n := int(min(int64(len(buf)), size-offset))
		chunk, err := remote.Peek(n)
		if err != nil {
			return offset, err
		}
		if _, err := io.ReadFull(local, buf[:n]); err != nil {
			break
		}
		if !bytes.Equal(chunk, buf[:n]) {
			break
		}
		remote.Discard(n) // Peek already buffered these bytes.
		progress.Write(chunk)
		offset += int64(n)
	}
	return offset, nil
}

func setReceivedModTime(path string, modified time.Time) error {
	if !modified.IsZero() {
		if err := os.Chtimes(path, time.Time{}, modified); err != nil {
			return fmt.Errorf("%w: %w", errLocalWrite, err)
		}
	}
	return nil
}

type blake3Manifest struct {
	Path         string
	Size         int64
	ModTime      time.Time
	BlockSize    int64
	ManifestSize int64
	LimitSize    int64
	Blocks       []blake3Block
}

type blake3Block struct {
	Type   string `json:"type"`
	Index  int    `json:"index"`
	Offset int64  `json:"offset"`
	Size   int64  `json:"size"`
	Hash   string `json:"hash"`
}

type repairRange struct {
	Offset int64
	Size   int64
}

type repairPlanKind string

const (
	repairPlanSparse       repairPlanKind = "SparseRepair"
	repairPlanTailResume   repairPlanKind = "TailResume"
	repairPlanTruncateOnly repairPlanKind = "TruncateOnly"
)

type repairPlan struct {
	Ranges          []repairRange
	TransferBytes   int64
	DirtyBytes      int64
	DirtyRangeCount int
	Kind            repairPlanKind
}

func (r repairRange) endInclusive() int64 {
	return r.Offset + r.Size - 1
}

func (d *Downloader) repairFile(ctx context.Context, client *http.Client, downloadURL, localPath string, file FileInfo, localSize int64, sink Sink, check *verificationProgress) (bool, int64, error) {
	manifest, plan, err := d.prepareRepairPlan(ctx, client, downloadURL, localPath, file, localSize, check)
	if err != nil {
		return false, 0, err
	}
	if localSize == manifest.Size && len(plan.Ranges) == 0 {
		if err := setReceivedModTime(localPath, manifest.ModTime); err != nil {
			return false, 0, err
		}
		d.setFileProgress(file.Path, manifest.Size)
		return true, 0, nil
	}

	if plan.Kind == repairPlanSparse && shouldRedownload(manifest.Size, plan.DirtyBytes, plan.DirtyRangeCount) {
		stage := "full-size"
		reason := "dirty bytes exceed 50% of remote size"
		if plan.DirtyRangeCount > maxRepairRangeCount {
			reason = fmt.Sprintf("dirty ranges exceed %d", maxRepairRangeCount)
			stage = "full-ranges"
		}
		check.update(stage, 0, 0)
		emit(sink, "log", "info", fmt.Sprintf("Repair check for %s: local=%s remote=%s, %d dirty range(s) totaling %s; full download selected (%s)",
			file.Path, formatBytes(localSize), formatBytes(manifest.Size), plan.DirtyRangeCount, formatBytes(plan.DirtyBytes), reason))
		return false, 0, nil
	}

	check.update("done", 0, 0)
	keptBytes := manifest.Size - plan.TransferBytes
	if keptBytes < 0 {
		keptBytes = 0
	}
	truncateBytes := int64(0)
	if localSize > manifest.Size {
		truncateBytes = localSize - manifest.Size
	}
	emit(sink, "log", "info", fmt.Sprintf("Repair plan for %s: kind=%s, local=%s remote=%s, keep %s, download %s in %d range request(s), dirty %s in %d range(s), truncate %s",
		file.Path, plan.Kind, formatBytes(localSize), formatBytes(manifest.Size), formatBytes(keptBytes), formatBytes(plan.TransferBytes), len(plan.Ranges), formatBytes(plan.DirtyBytes), plan.DirtyRangeCount, formatBytes(truncateBytes)))

	if err := os.MkdirAll(filepath.Dir(localPath), 0755); err != nil {
		return false, 0, err
	}
	out, err := os.OpenFile(localPath, os.O_CREATE|os.O_RDWR, 0644)
	if err != nil {
		return false, 0, fmt.Errorf("%w: %w", errLocalWrite, err)
	}
	defer out.Close()
	d.setFileProgress(file.Path, keptBytes)

	for _, repairRange := range plan.Ranges {
		if err := d.downloadRange(ctx, client, downloadURL, out, file.Path, repairRange, sink); err != nil {
			if errors.Is(err, errRangeUnsupported) {
				check.update("full-range-unsupported", 0, 0)
				emit(sink, "log", "info", fmt.Sprintf("Range request unsupported for %s; downloading full file", file.Path))
				return false, 0, nil
			}
			return false, 0, err
		}
	}

	if err := out.Truncate(manifest.Size); err != nil {
		return false, 0, err
	}
	if err := setReceivedModTime(localPath, manifest.ModTime); err != nil {
		return false, 0, err
	}
	d.setFileProgress(file.Path, manifest.Size)
	emit(sink, "log", "info", fmt.Sprintf("Repair completed for %s: %d range request(s), downloaded %s, final size %s",
		file.Path, len(plan.Ranges), formatBytes(plan.TransferBytes), formatBytes(manifest.Size)))
	return true, plan.TransferBytes, nil
}

func (d *Downloader) prepareRepairPlan(ctx context.Context, client *http.Client, downloadURL, localPath string, file FileInfo, localSize int64, check *verificationProgress) (*blake3Manifest, repairPlan, error) {
	manifestLimit := int64(0)
	if localSize < file.Size {
		manifestLimit = localSize
	}

	manifest, err := d.fetchManifest(ctx, client, downloadURL, manifestLimit, check)
	if err != nil && manifestLimit > 0 && errors.Is(err, errManifestUnsupported) {
		manifest, err = d.fetchManifest(ctx, client, downloadURL, 0, check)
	}
	if err != nil {
		return nil, repairPlan{}, err
	}
	plan, err := planRepair(ctx, localPath, localSize, manifest, check)
	return manifest, plan, err
}

// Verification has its own counters: hashed bytes are neither downloaded nor
// known to be reusable until the repair plan has been selected.
const verificationInterval = 250 * time.Millisecond

type verificationProgress struct {
	path string
	sink Sink

	mu          sync.Mutex
	timer       *time.Timer
	stage       string
	done, total int64
	last        time.Time
}

func newVerificationProgress(path string, sink Sink) *verificationProgress {
	p := &verificationProgress{path: path, sink: sink, stage: "remote"}
	if sink != nil {
		// A buffered sender may not send even a header for several minutes.
		// Show the latest snapshot if this check outlives the initial delay.
		p.timer = time.AfterFunc(verificationInterval, func() {
			p.mu.Lock()
			defer p.mu.Unlock()
			if p.stage != "done" && p.last.IsZero() {
				p.emitLocked()
			}
		})
	}
	return p
}

func (p *verificationProgress) update(stage string, done, total int64) {
	if p.sink == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	previous := p.stage
	p.stage, p.done, p.total = stage, done, total
	switch stage {
	case "done":
		if p.timer != nil {
			p.timer.Stop()
		}
		if previous == "done" || p.last.IsZero() {
			return
		}
	case "remote", "local":
		if p.last.IsZero() || (previous == stage && done < total && time.Since(p.last) < verificationInterval) {
			return
		}
	}
	p.emitLocked()
}

func (p *verificationProgress) emitLocked() {
	p.last = time.Now()
	p.sink(Event{Type: "verification", Level: "info", Time: p.last.Format(time.RFC3339Nano), CurrentFile: p.path, CheckStage: p.stage, CheckedBytes: p.done, CheckTotal: p.total})
}

func (d *Downloader) fetchManifest(ctx context.Context, client *http.Client, downloadURL string, limitSize int64, check *verificationProgress) (*blake3Manifest, error) {
	manifestURL, err := url.Parse(downloadURL)
	if err != nil {
		return nil, err
	}
	q := manifestURL.Query()
	q.Set("manifest", manifestAlgo)
	q.Set("block_size", fmt.Sprintf("%d", defaultManifestBlockSize))
	if limitSize > 0 {
		q.Set("limit_size", fmt.Sprintf("%d", limitSize))
	}
	manifestURL.RawQuery = q.Encode()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, manifestURL.String(), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Accept-Encoding", "zstd, gzip")

	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, errManifestUnsupported
	}

	reader, closeReader, err := responseReaderStrict(resp)
	if err != nil {
		if errors.Is(err, errUnsupportedEncoding) {
			return nil, errManifestUnsupported
		}
		return nil, err
	}
	if closeReader != nil {
		defer closeReader()
	}

	scanner := bufio.NewScanner(reader)
	scanner.Buffer(make([]byte, 64*1024), 8*1024*1024)
	var manifest blake3Manifest
	var covered, offset int64
	seenHeader := false
	for scanner.Scan() {
		line := scanner.Bytes()
		var typed struct {
			Type string `json:"type"`
		}
		if err := json.Unmarshal(line, &typed); err != nil {
			return nil, errManifestUnsupported
		}
		switch typed.Type {
		case "file":
			if seenHeader {
				return nil, errManifestUnsupported
			}
			seenHeader = true
			var header struct {
				Type         string `json:"type"`
				Path         string `json:"path"`
				Size         int64  `json:"size"`
				ModTime      string `json:"mod_time"`
				Algo         string `json:"algo"`
				BlockSize    int64  `json:"block_size"`
				ManifestSize int64  `json:"manifest_size"`
				LimitSize    int64  `json:"limit_size"`
			}
			if err := json.Unmarshal(line, &header); err != nil || header.Algo != manifestAlgo {
				return nil, errManifestUnsupported
			}
			modTime, err := time.Parse(time.RFC3339Nano, header.ModTime)
			if err != nil {
				return nil, errManifestUnsupported
			}
			if header.Size < 0 || header.ManifestSize < 0 || header.ManifestSize > header.Size {
				return nil, errManifestUnsupported
			}
			manifest.Path = header.Path
			manifest.Size = header.Size
			manifest.ModTime = modTime
			manifest.BlockSize = normalizeManifestBlockSize(header.BlockSize)
			manifest.ManifestSize = header.ManifestSize
			manifest.LimitSize = header.LimitSize
			covered = manifest.ManifestSize
			if covered == 0 {
				covered = manifest.Size
			}
			if covered < manifest.Size && (limitSize == 0 || covered < limitSize || covered%manifest.BlockSize != 0) {
				return nil, errManifestUnsupported
			}
		case "manifest_read_error":
			return nil, errManifestRead
		case "block":
			var block blake3Block
			if err := json.Unmarshal(line, &block); err != nil {
				return nil, errManifestUnsupported
			}
			if !seenHeader || offset >= covered || block.Index != len(manifest.Blocks) || block.Offset != offset || block.Size != min(manifest.BlockSize, covered-offset) {
				return nil, errManifestUnsupported
			}
			manifest.Blocks = append(manifest.Blocks, block)
			offset += block.Size
			check.update("remote", offset, covered)
		default:
			return nil, errManifestUnsupported
		}
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	if !seenHeader || offset != covered {
		return nil, errManifestUnsupported
	}
	return &manifest, nil
}

func planRepair(ctx context.Context, localPath string, localSize int64, manifest *blake3Manifest, check *verificationProgress) (repairPlan, error) {
	file, err := os.Open(localPath)
	if err != nil {
		return repairPlan{}, err
	}
	defer file.Close()

	// A limited manifest covers every reusable block. A partial local block
	// must be replaced along with the missing tail regardless of its hash.
	compareSize := manifest.Size
	if localSize < manifest.Size {
		compareSize = localSize / manifest.BlockSize * manifest.BlockSize
	}
	check.update("local", 0, compareSize)
	buffer := make([]byte, min(compareSize, manifest.BlockSize))
	var ranges []repairRange
	for _, block := range manifest.Blocks {
		if err := ctx.Err(); err != nil {
			return repairPlan{}, err
		}
		if block.Offset >= compareSize {
			break
		}
		chunk := buffer[:block.Size]
		if _, err := io.ReadFull(file, chunk); err != nil {
			return repairPlan{}, err
		}
		sum := blake3.Sum256(chunk)
		if hex.EncodeToString(sum[:]) != block.Hash {
			ranges = append(ranges, repairRange{Offset: block.Offset, Size: block.Size})
		}
		check.update("local", block.Offset+block.Size, compareSize)
	}
	if err := ctx.Err(); err != nil {
		return repairPlan{}, err
	}
	ranges = mergeRanges(ranges)
	plan := repairPlan{Kind: repairPlanSparse, DirtyRangeCount: len(ranges)}
	for _, r := range ranges {
		plan.DirtyBytes += r.Size
	}
	plan.TransferBytes = plan.DirtyBytes
	if localSize < manifest.Size {
		if len(ranges) == 0 {
			plan.Kind = repairPlanTailResume
		}
		tail := repairRange{Offset: compareSize, Size: manifest.Size - compareSize}
		ranges = mergeRanges(append(ranges, tail))
		plan.TransferBytes += tail.Size
	} else if localSize > manifest.Size && len(ranges) == 0 {
		plan.Kind = repairPlanTruncateOnly
	}
	plan.Ranges = ranges
	return plan, nil
}

func normalizeManifestBlockSize(blockSize int64) int64 {
	if blockSize <= 0 {
		return defaultManifestBlockSize
	}
	if blockSize < minManifestBlockSize {
		return minManifestBlockSize
	}
	if blockSize > maxManifestBlockSize {
		return maxManifestBlockSize
	}
	return blockSize
}

func mergeRanges(ranges []repairRange) []repairRange {
	if len(ranges) < 2 {
		return ranges
	}
	merged := ranges[:0]
	for _, current := range ranges {
		if len(merged) == 0 {
			merged = append(merged, current)
			continue
		}
		last := &merged[len(merged)-1]
		if last.Offset+last.Size == current.Offset {
			last.Size += current.Size
			continue
		}
		merged = append(merged, current)
	}
	return merged
}

func shouldRedownload(remoteSize, transferBytes int64, rangeCount int) bool {
	if remoteSize == 0 {
		return false
	}
	return rangeCount > maxRepairRangeCount || transferBytes > remoteSize/2
}

func (d *Downloader) downloadRange(ctx context.Context, client *http.Client, downloadURL string, out *os.File, filePath string, repairRange repairRange, sink Sink) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, downloadURL, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Range", fmt.Sprintf("bytes=%d-%d", repairRange.Offset, repairRange.endInclusive()))
	req.Header.Set("Accept-Encoding", "zstd, gzip")

	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusPartialContent {
		return errRangeUnsupported
	}

	reader, closeReader, err := responseReaderStrict(resp)
	if err != nil {
		return errRangeUnsupported
	}
	if closeReader != nil {
		defer closeReader()
	}

	writer := &repairProgressWriter{
		writer:     &writeAtWriter{file: out, offset: repairRange.Offset},
		downloader: d,
		sink:       sink,
		file:       filePath,
	}
	written, err := io.Copy(writer, reader)
	if err != nil {
		return err
	}
	if written != repairRange.Size {
		return fmt.Errorf("range repair wrote %d bytes for %s range %d-%d, want %d", written, filePath, repairRange.Offset, repairRange.endInclusive(), repairRange.Size)
	}
	return nil
}

type writeAtWriter struct {
	file   *os.File
	offset int64
}

func (w *writeAtWriter) Write(data []byte) (int, error) {
	n, err := w.file.WriteAt(data, w.offset)
	w.offset += int64(n)
	return n, err
}

type repairProgressWriter struct {
	writer     io.Writer
	downloader *Downloader
	sink       Sink
	file       string
	lastEmit   time.Time
}

func (w *repairProgressWriter) Write(data []byte) (int, error) {
	n, err := w.writer.Write(data)
	if n > 0 {
		w.downloader.addFileProgress(w.file, int64(n))
		w.downloader.progress.intervalBytes.Add(int64(n))
		if time.Since(w.lastEmit) > time.Second {
			w.lastEmit = time.Now()
			emitProgress(w.sink, w.downloader.progress, w.file, false)
		}
	}
	return n, err
}

func (d *Downloader) localPath(file FileInfo) (string, error) {
	return ResolveLocalPath(d.root, file)
}

func singleFileFromHeaders(resp *http.Response) (FileInfo, bool) {
	disposition := resp.Header.Get("Content-Disposition")
	name := ""
	if disposition != "" {
		if _, params, err := mime.ParseMediaType(disposition); err == nil {
			name = params["filename"]
		}
	}
	name = safeLocalFilename(name)
	if name == "" {
		return FileInfo{}, false
	}

	size := resp.ContentLength
	if size < 0 {
		size = 0
	}
	return FileInfo{
		Name:    name,
		IsDir:   false,
		ModTime: headerModTime(resp.Header.Get("Last-Modified")),
		Size:    size,
		Path:    "/",
	}, true
}

func safeLocalFilename(name string) string {
	name = strings.TrimSpace(name)
	if name == "" {
		return ""
	}
	name = strings.ReplaceAll(name, "\\", "/")
	name = path.Base(path.Clean("/" + name))
	name = strings.TrimSpace(name)
	if name == "." || name == "/" || name == "" {
		return ""
	}
	return name
}

func headerModTime(value string) time.Time {
	if value == "" {
		return time.Time{}
	}
	if t, err := http.ParseTime(value); err == nil {
		return t
	}
	return time.Time{}
}

func (d *Downloader) setFileProgress(file string, absoluteBytes int64) int64 {
	if absoluteBytes < 0 {
		absoluteBytes = 0
	}
	d.countedMu.Lock()
	previous := d.counted[file]
	if previous == absoluteBytes {
		d.countedMu.Unlock()
		return 0
	}
	d.counted[file] = absoluteBytes
	d.countedMu.Unlock()
	delta := absoluteBytes - previous
	d.progress.doneBytes.Add(delta)
	return delta
}

func (d *Downloader) addFileProgress(file string, delta int64) {
	if delta <= 0 {
		return
	}
	d.countedMu.Lock()
	d.counted[file] += delta
	d.countedMu.Unlock()
	d.progress.doneBytes.Add(delta)
}

type progressWriter struct {
	writer     io.Writer
	downloader *Downloader
	sink       Sink
	file       string
	offset     int64
	written    int64
	lastEmit   time.Time
}

func (w *progressWriter) Write(data []byte) (int, error) {
	n, err := w.writer.Write(data)
	if n > 0 {
		w.written += int64(n)
		delta := w.downloader.setFileProgress(w.file, w.offset+w.written)
		if delta > 0 {
			w.downloader.progress.intervalBytes.Add(delta)
		}
		if time.Since(w.lastEmit) > time.Second {
			w.lastEmit = time.Now()
			emitProgress(w.sink, w.downloader.progress, w.file, false)
		}
	}
	return n, err
}

func filterFiles(files []FileInfo, includePaths []string, excludePaths []string) []FileInfo {
	include := normalizePathSet(includePaths)
	exclude := normalizePathSet(excludePaths)
	if len(include) == 0 && len(exclude) == 0 {
		return files
	}

	includeSet := pathSetMap(include)
	excludeSet := pathSetMap(exclude)
	filtered := make([]FileInfo, 0, len(files))
	for _, file := range files {
		if shouldIncludePathInSet(normalizeRemotePath(file.Path), includeSet, excludeSet) {
			filtered = append(filtered, file)
		}
	}
	return filtered
}

func normalizePathSet(paths []string) []string {
	normalized := make([]string, 0, len(paths))
	seen := make(map[string]struct{}, len(paths))
	for _, item := range paths {
		cleaned := normalizeRemotePath(item)
		if cleaned != "" {
			cleaned = strings.TrimRight(cleaned, "/")
			if cleaned == "" {
				cleaned = "/"
			}
			if _, ok := seen[cleaned]; !ok {
				seen[cleaned] = struct{}{}
				normalized = append(normalized, cleaned)
			}
		}
	}
	return normalized
}

func pathSetMap(paths []string) map[string]struct{} {
	if len(paths) == 0 {
		return nil
	}
	set := make(map[string]struct{}, len(paths))
	for _, item := range paths {
		set[item] = struct{}{}
	}
	return set
}

func shouldIncludePath(filePath string, include, exclude []string) bool {
	return shouldIncludePathInSet(filePath, pathSetMap(include), pathSetMap(exclude))
}

func shouldIncludePathInSet(filePath string, include, exclude map[string]struct{}) bool {
	includeRank := longestPathMatchInSet(filePath, include)
	if len(include) > 0 && includeRank < 0 {
		return false
	}
	if len(include) == 0 {
		includeRank = 0
	}
	excludeRank := longestPathMatchInSet(filePath, exclude)
	return excludeRank < 0 || includeRank > excludeRank
}

func longestPathMatch(filePath string, paths []string) int {
	return longestPathMatchInSet(filePath, pathSetMap(paths))
}

func longestPathMatchInSet(filePath string, paths map[string]struct{}) int {
	if len(paths) == 0 {
		return -1
	}
	filePath = strings.TrimRight(normalizeRemotePath(filePath), "/")
	if filePath == "" {
		filePath = "/"
	}
	if filePath != "/" {
		candidate := filePath
		for {
			if _, ok := paths[candidate]; ok {
				return strings.Count(candidate, "/") + 1
			}
			slash := strings.LastIndexByte(candidate, '/')
			if slash <= 0 {
				break
			}
			candidate = candidate[:slash]
		}
	}
	if _, ok := paths["/"]; ok {
		return 0
	}
	return -1
}

func dropRootDirectoryEntries(files []FileInfo) []FileInfo {
	filtered := files[:0]
	for _, file := range files {
		if file.IsDir && normalizeRemotePath(file.Path) == "/" {
			continue
		}
		filtered = append(filtered, file)
	}
	return filtered
}

func normalizeRemotePath(remotePath string) string {
	cleaned := path.Clean(remotePath)
	if cleaned == "." {
		return "/"
	}
	if !strings.HasPrefix(cleaned, "/") {
		cleaned = "/" + cleaned
	}
	return cleaned
}

func responseReader(resp *http.Response) (io.Reader, func(), error) {
	switch resp.Header.Get("Content-Encoding") {
	case "zstd":
		reader, err := zstd.NewReader(resp.Body)
		if err != nil {
			return nil, nil, err
		}
		return reader, reader.Close, nil
	case "gzip":
		reader, err := gzip.NewReader(resp.Body)
		if err != nil {
			return nil, nil, err
		}
		return reader, func() { _ = reader.Close() }, nil
	default:
		return resp.Body, nil, nil
	}
}

func responseReaderStrict(resp *http.Response) (io.Reader, func(), error) {
	switch strings.ToLower(strings.TrimSpace(resp.Header.Get("Content-Encoding"))) {
	case "zstd":
		reader, err := zstd.NewReader(resp.Body)
		if err != nil {
			return nil, nil, err
		}
		return reader, reader.Close, nil
	case "gzip":
		reader, err := gzip.NewReader(resp.Body)
		if err != nil {
			return nil, nil, err
		}
		return reader, func() { _ = reader.Close() }, nil
	case "", "identity":
		return resp.Body, nil, nil
	default:
		return nil, nil, errUnsupportedEncoding
	}
}

func formatBytes(value int64) string {
	const unit = 1024
	if value < unit {
		return fmt.Sprintf("%d B", value)
	}
	div, exp := int64(unit), 0
	for n := value / unit; n >= unit; n /= unit {
		div *= unit
		exp++
	}
	return fmt.Sprintf("%.1f %cB", float64(value)/float64(div), "KMGTPE"[exp])
}

func resolveURL(serverURL, remotePath string) (string, error) {
	base, err := url.Parse(serverURL)
	if err != nil {
		return "", err
	}
	cleanPath := path.Clean(remotePath)
	if cleanPath == "." {
		cleanPath = "/"
	}
	if !strings.HasPrefix(cleanPath, "/") {
		cleanPath = "/" + cleanPath
	}
	base.Path = cleanPath
	base.RawPath = encodePath(cleanPath)
	base.RawQuery = ""
	base.Fragment = ""
	return base.String(), nil
}

func encodePath(remotePath string) string {
	parts := strings.Split(remotePath, "/")
	for i, part := range parts {
		parts[i] = url.PathEscape(part)
	}
	encoded := strings.Join(parts, "/")
	if !strings.HasPrefix(encoded, "/") {
		encoded = "/" + encoded
	}
	return encoded
}

func emit(sink Sink, typ, level, message string) {
	if sink == nil {
		return
	}
	sink(Event{
		Type:    typ,
		Level:   level,
		Message: message,
		Time:    time.Now().Format(time.RFC3339),
	})
}

func emitProgress(sink Sink, p *progress, file string, force bool) {
	if sink == nil {
		return
	}
	now := time.Now()
	nowNano := now.UnixNano()
	if !force {
		lastEmit := p.lastEmitNanos.Load()
		if lastEmit > 0 && nowNano-lastEmit < int64(time.Second) {
			return
		}
		if !p.lastEmitNanos.CompareAndSwap(lastEmit, nowNano) {
			return
		}
	} else {
		p.lastEmitNanos.Store(nowNano)
	}
	last := time.Unix(0, p.lastSpeedNanos.Swap(now.UnixNano()))
	seconds := now.Sub(last).Seconds()
	speed := int64(0)
	if seconds > 0 {
		speed = int64(float64(p.intervalBytes.Swap(0)) / seconds)
	}
	sink(Event{
		Type:           "progress",
		Level:          "info",
		Message:        "download progress",
		Time:           now.Format(time.RFC3339),
		TotalFiles:     p.totalFiles.Load(),
		DoneFiles:      p.doneFiles.Load(),
		TotalDirs:      p.totalDirs.Load(),
		DoneDirs:       p.doneDirs.Load(),
		SkippedFiles:   p.skippedFiles.Load(),
		ResumedFiles:   p.resumedFiles.Load(),
		FailedFiles:    p.failedFiles.Load(),
		TotalBytes:     p.totalBytes.Load(),
		DoneBytes:      p.doneBytes.Load(),
		BytesPerSecond: speed,
		CurrentFile:    file,
	})
}
