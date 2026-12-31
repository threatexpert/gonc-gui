package httpdownload

import (
	"context"
	"encoding/hex"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"testing/synctest"
	"time"

	"github.com/zeebo/blake3"
)

func TestDownloaderRetriesInterruptedOldServerWithFullRedownload(t *testing.T) {
	content := []byte("0123456789")
	var hits atomic.Int32
	var resumeRange atomic.Value
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			_, _ = fmt.Fprintf(w, `{"name":"file.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/file.bin"}`+"\n", time.Now().Format(time.RFC3339), len(content))
			return
		}

		hit := hits.Add(1)
		if hit == 1 {
			w.Header().Set("Content-Length", fmt.Sprint(len(content)))
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write(content[:5])
			if flusher, ok := w.(http.Flusher); ok {
				flusher.Flush()
			}
			return
		}

		resumeRange.Store(r.Header.Get("Range"))
		if r.Header.Get("Range") == "" {
			_, _ = w.Write(content)
			return
		}
		w.Header().Set("Content-Range", fmt.Sprintf("bytes 5-%d/%d", len(content)-1, len(content)))
		w.WriteHeader(http.StatusPartialContent)
		_, _ = w.Write(content[5:])
	}))
	defer server.Close()

	root := t.TempDir()
	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}

	var maxDone atomic.Int64
	err = downloader.Start(context.Background(), func(event Event) {
		if event.Type == "progress" {
			for {
				current := maxDone.Load()
				if event.DoneBytes <= current || maxDone.CompareAndSwap(current, event.DoneBytes) {
					break
				}
			}
		}
	})
	if err != nil {
		t.Fatal(err)
	}

	data, err := os.ReadFile(filepath.Join(root, "file.bin"))
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("downloaded content = %q, want %q", data, content)
	}
	if maxDone.Load() > int64(len(content)) {
		t.Fatalf("progress counted %d bytes, want at most %d", maxDone.Load(), len(content))
	}
	if hits.Load() != 2 {
		t.Fatalf("download attempts = %d, want 2", hits.Load())
	}
	if got, _ := resumeRange.Load().(string); got != "" {
		t.Fatalf("resume range = %q, want empty Range after manifest fallback", got)
	}
}

func TestDownloaderRepairsDirtyBlockWithBlake3Manifest(t *testing.T) {
	content := make([]byte, 3*64*1024)
	for i := range content {
		content[i] = byte(i % 251)
	}
	modTime := time.Date(2026, 7, 3, 12, 0, 0, 0, time.UTC)
	blockSize := int64(64 * 1024)
	var ranges []string
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			if r.URL.Query().Get("manifest") == "blake3" {
				writeBlake3Manifest(t, w, "/file.bin", content, modTime, blockSize)
				return
			}
			_, _ = fmt.Fprintf(w, `{"name":"file.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/file.bin"}`+"\n", modTime.Format(time.RFC3339Nano), len(content))
			return
		}
		if r.URL.Path != "/file.bin" {
			http.NotFound(w, r)
			return
		}
		if rangeHeader := r.Header.Get("Range"); rangeHeader != "" {
			ranges = append(ranges, rangeHeader)
			wantRange := fmt.Sprintf("bytes=%d-%d", blockSize, 2*blockSize-1)
			if rangeHeader != wantRange {
				t.Fatalf("Range = %q, want %s", rangeHeader, wantRange)
			}
			w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", blockSize, 2*blockSize-1, len(content)))
			w.WriteHeader(http.StatusPartialContent)
			_, _ = w.Write(content[blockSize : 2*blockSize])
			return
		}
		_, _ = w.Write(content)
	}))
	defer server.Close()

	root := t.TempDir()
	localPath := filepath.Join(root, "file.bin")
	localContent := append([]byte(nil), content...)
	localContent[blockSize] ^= 0xff
	if err := os.WriteFile(localPath, localContent, 0644); err != nil {
		t.Fatal(err)
	}

	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := downloader.Start(context.Background(), nil); err != nil {
		t.Fatal(err)
	}

	data, err := os.ReadFile(localPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("downloaded content = %q, want %q", data, content)
	}
	if len(ranges) != 1 {
		t.Fatalf("range requests = %v, want one repair range", ranges)
	}
}

func TestDownloaderTailResumeBypassesFullRedownloadThreshold(t *testing.T) {
	blockSize := int64(64 * 1024)
	content := make([]byte, 5*int(blockSize))
	for i := range content {
		content[i] = byte(i % 251)
	}
	modTime := time.Date(2026, 7, 4, 12, 0, 0, 0, time.UTC)
	localSize := blockSize + blockSize/2
	var manifestLimit string
	var ranges []string
	var fullDownloads int

	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			if r.URL.Query().Get("manifest") == "blake3" {
				manifestLimit = r.URL.Query().Get("limit_size")
				writeBlake3ManifestLimited(t, w, "/file.bin", content, modTime, blockSize, localSize)
				return
			}
			_, _ = fmt.Fprintf(w, `{"name":"file.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/file.bin"}`+"\n", modTime.Format(time.RFC3339Nano), len(content))
			return
		}
		if r.URL.Path != "/file.bin" {
			http.NotFound(w, r)
			return
		}
		if rangeHeader := r.Header.Get("Range"); rangeHeader != "" {
			ranges = append(ranges, rangeHeader)
			wantRange := fmt.Sprintf("bytes=%d-%d", blockSize, len(content)-1)
			if rangeHeader != wantRange {
				t.Fatalf("Range = %q, want %s", rangeHeader, wantRange)
			}
			w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", blockSize, len(content)-1, len(content)))
			w.WriteHeader(http.StatusPartialContent)
			_, _ = w.Write(content[blockSize:])
			return
		}
		fullDownloads++
		_, _ = w.Write(content)
	}))
	defer server.Close()

	root := t.TempDir()
	localPath := filepath.Join(root, "file.bin")
	if err := os.WriteFile(localPath, content[:localSize], 0644); err != nil {
		t.Fatal(err)
	}

	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := downloader.Start(context.Background(), nil); err != nil {
		t.Fatal(err)
	}

	data, err := os.ReadFile(localPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("downloaded content mismatch")
	}
	if manifestLimit != fmt.Sprint(localSize) {
		t.Fatalf("manifest limit_size = %q, want %d", manifestLimit, localSize)
	}
	if len(ranges) != 1 {
		t.Fatalf("range requests = %v, want one tail range", ranges)
	}
	if fullDownloads != 0 {
		t.Fatalf("full downloads = %d, want 0", fullDownloads)
	}
}

func TestDownloaderSparseRepairThresholdIgnoresMissingTail(t *testing.T) {
	blockSize := int64(64 * 1024)
	content := make([]byte, 8*int(blockSize))
	for i := range content {
		content[i] = byte(i % 251)
	}
	modTime := time.Date(2026, 7, 4, 13, 0, 0, 0, time.UTC)
	localSize := 3*blockSize + 97
	var manifests atomic.Int32
	waiting := make(chan struct{}, 1)
	var ranges []string
	var fullDownloads int

	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			if r.URL.Query().Get("manifest") == "blake3" {
				manifests.Add(1)
				// Simulate a legacy sender that buffers the entire response.
				select {
				case <-waiting:
				case <-time.After(5 * time.Second):
					t.Error("waiting stage never became visible")
				}
				if r.URL.Query().Get("limit_size") != "" {
					writeBlake3ManifestLimited(t, w, "/file.bin", content, modTime, blockSize, localSize)
					return
				}
				writeBlake3Manifest(t, w, "/file.bin", content, modTime, blockSize)
				return
			}
			_, _ = fmt.Fprintf(w, `{"name":"file.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/file.bin"}`+"\n", modTime.Format(time.RFC3339Nano), len(content))
			return
		}
		if r.URL.Path != "/file.bin" {
			http.NotFound(w, r)
			return
		}
		if rangeHeader := r.Header.Get("Range"); rangeHeader != "" {
			ranges = append(ranges, rangeHeader)
			switch rangeHeader {
			case fmt.Sprintf("bytes=%d-%d", 0, blockSize-1):
				w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", 0, blockSize-1, len(content)))
				w.WriteHeader(http.StatusPartialContent)
				_, _ = w.Write(content[:blockSize])
			case fmt.Sprintf("bytes=%d-%d", 3*blockSize, len(content)-1):
				w.Header().Set("Content-Range", fmt.Sprintf("bytes %d-%d/%d", 3*blockSize, len(content)-1, len(content)))
				w.WriteHeader(http.StatusPartialContent)
				_, _ = w.Write(content[3*blockSize:])
			default:
				t.Fatalf("unexpected Range = %q", rangeHeader)
			}
			return
		}
		fullDownloads++
		_, _ = w.Write(content)
	}))
	defer server.Close()

	root := t.TempDir()
	localPath := filepath.Join(root, "file.bin")
	localContent := append([]byte(nil), content[:localSize]...)
	localContent[0] ^= 0xff
	if err := os.WriteFile(localPath, localContent, 0644); err != nil {
		t.Fatal(err)
	}

	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}
	var checks []Event
	if err := downloader.Start(context.Background(), func(event Event) {
		if event.Type == "verification" {
			checks = append(checks, event)
			if event.CheckStage == "remote" && event.CheckTotal == 0 {
				waiting <- struct{}{}
			}
		}
	}); err != nil {
		t.Fatal(err)
	}

	data, err := os.ReadFile(localPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("downloaded content mismatch")
	}
	if manifests.Load() != 1 {
		t.Fatalf("got %d manifests, want one limited request", manifests.Load())
	}
	var stages []string
	var previous Event
	for _, event := range checks {
		if event.CurrentFile != "/file.bin" || event.DoneBytes != 0 {
			t.Fatalf("wrong file or transfer counter: %+v", event)
		}
		if previous.CheckStage != event.CheckStage {
			stages = append(stages, event.CheckStage)
		} else if event.CheckedBytes < previous.CheckedBytes {
			t.Fatal("verification regressed")
		}
		if event.CheckStage == "local" && event.CheckedBytes == 0 && previous.CheckedBytes != 4*blockSize {
			t.Fatalf("remote verification ended at %+v", previous)
		}
		if event.CheckStage == "done" && (previous.CheckedBytes != 3*blockSize || previous.CheckedBytes != previous.CheckTotal) {
			t.Fatalf("local verification ended at %+v", previous)
		}
		previous = event
	}
	if !reflect.DeepEqual(stages, []string{"remote", "local", "done"}) {
		t.Fatalf("stages = %v", stages)
	}
	wantRanges := []string{
		fmt.Sprintf("bytes=%d-%d", 0, blockSize-1),
		fmt.Sprintf("bytes=%d-%d", 3*blockSize, len(content)-1),
	}
	if !reflect.DeepEqual(ranges, wantRanges) {
		t.Fatalf("range requests = %v, want %v", ranges, wantRanges)
	}
	if fullDownloads != 0 {
		t.Fatalf("full downloads = %d, want 0", fullDownloads)
	}
}

func TestDownloaderDoesNotRetryHTTPStatusError(t *testing.T) {
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			_, _ = fmt.Fprintf(w, `{"name":"bad.bin","is_dir":false,"mod_time":"%s","size":10,"path":"/bad.bin"}`+"\n", time.Now().Format(time.RFC3339))
			return
		}

		hits.Add(1)
		http.Error(w, "cannot read file", http.StatusInternalServerError)
	}))
	defer server.Close()

	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     t.TempDir(),
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}

	var retryLogs atomic.Int32
	err = downloader.Start(context.Background(), func(event Event) {
		if event.Type == "log" && strings.Contains(event.Message, "retrying") {
			retryLogs.Add(1)
		}
	})
	if err == nil {
		t.Fatal("Start returned nil, want HTTP status error")
	}
	if !strings.Contains(err.Error(), "server returned 500 Internal Server Error for /bad.bin") {
		t.Fatalf("error = %q, want HTTP 500 status error", err.Error())
	}
	if hits.Load() != 1 {
		t.Fatalf("download attempts = %d, want 1", hits.Load())
	}
	if retryLogs.Load() != 0 {
		t.Fatalf("retry logs = %d, want 0", retryLogs.Load())
	}
}

func TestDownloaderProgressReportsSkippedAndFailedFiles(t *testing.T) {
	skipContent := []byte("already here")
	freshContent := []byte("new content")
	modTime := time.Date(2026, 7, 3, 13, 0, 0, 0, time.UTC)
	var skipHits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			now := modTime.Format(time.RFC3339)
			_, _ = fmt.Fprintf(w, `{"name":"root","is_dir":true,"mod_time":"%s","size":0,"path":"/root"}`+"\n", now)
			_, _ = fmt.Fprintf(w, `{"name":"skip.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/skip.bin"}`+"\n", now, len(skipContent))
			_, _ = fmt.Fprintf(w, `{"name":"fresh.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/fresh.bin"}`+"\n", now, len(freshContent))
			_, _ = fmt.Fprintf(w, `{"name":"bad.bin","is_dir":false,"mod_time":"%s","size":10,"path":"/bad.bin"}`+"\n", now)
			return
		}

		switch r.URL.Path {
		case "/skip.bin":
			skipHits.Add(1)
			_, _ = w.Write(skipContent)
		case "/fresh.bin":
			_, _ = w.Write(freshContent)
		case "/bad.bin":
			http.Error(w, "cannot read file", http.StatusInternalServerError)
		default:
			http.NotFound(w, r)
		}
	}))
	defer server.Close()

	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "skip.bin"), skipContent, 0644); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(filepath.Join(root, "skip.bin"), time.Now(), modTime); err != nil {
		t.Fatal(err)
	}
	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}

	var lastProgress Event
	err = downloader.Start(context.Background(), func(event Event) {
		if event.Type == "progress" {
			lastProgress = event
		}
	})
	if err == nil {
		t.Fatal("Start returned nil, want HTTP status error")
	}
	if skipHits.Load() != 0 {
		t.Fatalf("skip.bin requests = %d, want 0", skipHits.Load())
	}
	if lastProgress.TotalFiles != 3 {
		t.Fatalf("total files = %d, want 3", lastProgress.TotalFiles)
	}
	if lastProgress.TotalDirs != 1 || lastProgress.DoneDirs != 1 {
		t.Fatalf("dir progress = %d/%d, want 1/1", lastProgress.DoneDirs, lastProgress.TotalDirs)
	}
	if lastProgress.DoneFiles != 2 {
		t.Fatalf("done files = %d, want 2", lastProgress.DoneFiles)
	}
	if lastProgress.SkippedFiles != 1 {
		t.Fatalf("skipped files = %d, want 1", lastProgress.SkippedFiles)
	}
	if lastProgress.FailedFiles != 1 {
		t.Fatalf("failed files = %d, want 1", lastProgress.FailedFiles)
	}
	if lastProgress.DoneBytes != int64(len(skipContent)+len(freshContent)) {
		t.Fatalf("done bytes = %d, want %d", lastProgress.DoneBytes, len(skipContent)+len(freshContent))
	}
}

func TestDownloaderDoesNotCreateSingleRootDirectoryPlaceholder(t *testing.T) {
	content := []byte("inside single shared root")
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			now := time.Now().Format(time.RFC3339)
			_, _ = fmt.Fprintf(w, `{"name":"tools","is_dir":true,"mod_time":"%s","size":0,"path":"/"}`+"\n", now)
			_, _ = fmt.Fprintf(w, `{"name":"a.txt","is_dir":false,"mod_time":"%s","size":%d,"path":"/a.txt"}`+"\n", now, len(content))
			return
		}
		if r.URL.Path == "/a.txt" {
			_, _ = w.Write(content)
			return
		}
		http.NotFound(w, r)
	}))
	defer server.Close()

	root := t.TempDir()
	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}

	var lastProgress Event
	if err := downloader.Start(context.Background(), func(event Event) {
		if event.Type == "progress" {
			lastProgress = event
		}
	}); err != nil {
		t.Fatal(err)
	}

	if _, err := os.Stat(filepath.Join(root, "tools")); !os.IsNotExist(err) {
		t.Fatalf("single root placeholder directory exists or stat failed unexpectedly: %v", err)
	}
	data, err := os.ReadFile(filepath.Join(root, "a.txt"))
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("downloaded content = %q, want %q", data, content)
	}
	if lastProgress.TotalDirs != 0 {
		t.Fatalf("total dirs = %d, want 0 for root placeholder", lastProgress.TotalDirs)
	}
	if lastProgress.TotalFiles != 1 || lastProgress.DoneFiles != 1 {
		t.Fatalf("file progress = %d/%d, want 1/1", lastProgress.DoneFiles, lastProgress.TotalFiles)
	}
}

func TestFilterFilesIncludeExcludeMostSpecificRuleWins(t *testing.T) {
	files := []FileInfo{
		{Path: "/dir/a.bin"},
		{Path: "/dir/b.bin"},
		{Path: "/dir/sub/drop.bin"},
		{Path: "/dir/sub/keep.bin"},
		{Path: "/other.bin"},
	}

	filtered := filterFiles(files,
		[]string{"/dir", "/dir/sub/keep.bin"},
		[]string{"/dir/a.bin", "/dir/sub"},
	)

	var got []string
	for _, file := range filtered {
		got = append(got, file.Path)
	}
	want := []string{"/dir/b.bin", "/dir/sub/keep.bin"}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		t.Fatalf("filtered paths = %v, want %v", got, want)
	}
}

func TestDownloaderOverwriteModeRedownloadsExistingFile(t *testing.T) {
	content := []byte("new")
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.Header.Get("Accept"), "application/json") {
			_, _ = fmt.Fprintf(w, `{"name":"file.bin","is_dir":false,"mod_time":"%s","size":%d,"path":"/file.bin"}`+"\n", time.Now().Format(time.RFC3339), len(content))
			return
		}
		if r.URL.Path == "/file.bin" {
			hits.Add(1)
			_, _ = w.Write(content)
			return
		}
		http.NotFound(w, r)
	}))
	defer server.Close()

	root := t.TempDir()
	localPath := filepath.Join(root, "file.bin")
	if err := os.WriteFile(localPath, []byte("old-longer-content"), 0644); err != nil {
		t.Fatal(err)
	}
	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      false,
	})
	if err != nil {
		t.Fatal(err)
	}

	var lastProgress Event
	if err := downloader.Start(context.Background(), func(event Event) {
		if event.Type == "progress" {
			lastProgress = event
		}
	}); err != nil {
		t.Fatal(err)
	}

	if hits.Load() != 1 {
		t.Fatalf("download requests = %d, want 1", hits.Load())
	}
	data, err := os.ReadFile(localPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("file content = %q, want %q", data, content)
	}
	if lastProgress.SkippedFiles != 0 || lastProgress.ResumedFiles != 0 {
		t.Fatalf("skip/resume = %d/%d, want 0/0", lastProgress.SkippedFiles, lastProgress.ResumedFiles)
	}
}

func TestListSynthesizesSingleFileFromAttachment(t *testing.T) {
	content := []byte("single file content")
	modTime := time.Date(2026, 6, 14, 14, 17, 48, 0, time.UTC)
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Disposition", `attachment; filename="OpenAI.Codex.7z"`)
		w.Header().Set("Content-Length", fmt.Sprint(len(content)))
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Last-Modified", modTime.Format(http.TimeFormat))
		_, _ = w.Write(content)
	}))
	defer server.Close()

	files, err := List(context.Background(), server.URL, "/")
	if err != nil {
		t.Fatal(err)
	}
	if len(files) != 1 {
		t.Fatalf("files length = %d, want 1", len(files))
	}
	if files[0].Name != "OpenAI.Codex.7z" || files[0].Path != "/" || files[0].Size != int64(len(content)) {
		t.Fatalf("single file = %+v", files[0])
	}

	root := t.TempDir()
	downloader, err := New(Config{
		ServerURL:   server.URL,
		SaveDir:     root,
		Concurrency: 1,
		Resume:      true,
	})
	if err != nil {
		t.Fatal(err)
	}
	if err := downloader.Start(context.Background(), nil); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(filepath.Join(root, "OpenAI.Codex.7z"))
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != string(content) {
		t.Fatalf("downloaded content = %q, want %q", data, content)
	}
}

func TestSingleFileNameCannotEscapeSaveDirectory(t *testing.T) {
	root := t.TempDir()
	downloader, err := New(Config{ServerURL: "http://127.0.0.1", SaveDir: root})
	if err != nil {
		t.Fatal(err)
	}

	localPath, err := downloader.localPath(FileInfo{
		Name: "OpenAI/../../../../../../Windows/notepad.exe",
		Path: "/",
	})
	if err != nil {
		t.Fatal(err)
	}
	if localPath != filepath.Join(root, "notepad.exe") {
		t.Fatalf("local path = %q, want %q", localPath, filepath.Join(root, "notepad.exe"))
	}
	if rel, err := filepath.Rel(root, localPath); err != nil || strings.HasPrefix(rel, "..") || filepath.IsAbs(rel) {
		t.Fatalf("local path escapes root: %q", localPath)
	}
}

func TestNewDirectHTTPClientDisablesProxyWithoutMutatingDefaultTransport(t *testing.T) {
	defaultTransport, ok := http.DefaultTransport.(*http.Transport)
	if !ok {
		t.Fatalf("default transport type = %T, want *http.Transport", http.DefaultTransport)
	}
	defaultProxy := defaultTransport.Proxy

	client := newDirectHTTPClient()
	transport, ok := client.Transport.(*http.Transport)
	if !ok {
		t.Fatalf("receiver transport type = %T, want *http.Transport", client.Transport)
	}
	if transport == defaultTransport {
		t.Fatal("receiver transport aliases http.DefaultTransport")
	}
	if transport.Proxy != nil {
		t.Fatal("receiver transport still has a proxy function")
	}
	if defaultTransport.Proxy == nil || reflect.ValueOf(defaultTransport.Proxy).Pointer() != reflect.ValueOf(defaultProxy).Pointer() {
		t.Fatal("http.DefaultTransport proxy configuration was mutated")
	}
}

func TestReceiverHTTPClientCanListFilesDirectly(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = fmt.Fprintln(w, `{"name":"file.txt","is_dir":false,"size":4,"path":"/file.txt"}`)
	}))
	defer server.Close()

	files, err := List(context.Background(), server.URL, "/")
	if err != nil {
		t.Fatal(err)
	}
	if len(files) != 1 || files[0].Path != "/file.txt" {
		t.Fatalf("files = %#v, want /file.txt", files)
	}
}

func writeBlake3Manifest(t *testing.T, w http.ResponseWriter, remotePath string, content []byte, modTime time.Time, blockSize int64) {
	t.Helper()
	w.Header().Set("Content-Type", "application/x-ndjson")
	_, _ = fmt.Fprintf(w, `{"type":"file","path":%q,"size":%d,"mod_time":%q,"algo":"blake3","block_size":%d}`+"\n",
		remotePath, len(content), modTime.Format(time.RFC3339Nano), blockSize)
	for index, offset := 0, 0; offset < len(content); index, offset = index+1, offset+int(blockSize) {
		end := offset + int(blockSize)
		if end > len(content) {
			end = len(content)
		}
		sum := blake3.Sum256(content[offset:end])
		_, _ = fmt.Fprintf(w, `{"type":"block","index":%d,"offset":%d,"size":%d,"hash":%q}`+"\n",
			index, offset, end-offset, hex.EncodeToString(sum[:]))
	}
}

func writeBlake3ManifestLimited(t *testing.T, w http.ResponseWriter, remotePath string, content []byte, modTime time.Time, blockSize, limitSize int64) {
	t.Helper()
	manifestSize := ((limitSize + blockSize - 1) / blockSize) * blockSize
	if manifestSize > int64(len(content)) {
		manifestSize = int64(len(content))
	}
	w.Header().Set("Content-Type", "application/x-ndjson")
	_, _ = fmt.Fprintf(w, `{"type":"file","path":%q,"size":%d,"mod_time":%q,"algo":"blake3","block_size":%d,"manifest_size":%d,"limit_size":%d}`+"\n",
		remotePath, len(content), modTime.Format(time.RFC3339Nano), blockSize, manifestSize, limitSize)
	for index, offset := 0, 0; offset < int(manifestSize); index, offset = index+1, offset+int(blockSize) {
		end := offset + int(blockSize)
		if end > int(manifestSize) {
			end = int(manifestSize)
		}
		sum := blake3.Sum256(content[offset:end])
		_, _ = fmt.Fprintf(w, `{"type":"block","index":%d,"offset":%d,"size":%d,"hash":%q}`+"\n",
			index, offset, end-offset, hex.EncodeToString(sum[:]))
	}
}

func TestPlanRepairCancelDuringLocalCheck(t *testing.T) {
	const size = minManifestBlockSize
	path := filepath.Join(t.TempDir(), "cancel.bin")
	if err := os.WriteFile(path, make([]byte, 2*size), 0600); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	m := &blake3Manifest{Size: 2 * size, BlockSize: size, Blocks: []blake3Block{{Size: size}, {Index: 1, Offset: size, Size: size}}}
	progress := verificationProgress{stage: "remote", last: time.Now(), sink: func(e Event) {
		if e.CheckStage == "local" {
			cancel()
		}
	}}
	if _, err := planRepair(ctx, path, m.Size, m, &progress); err != context.Canceled {
		t.Fatalf("cancelled check returned %v", err)
	}
}

func TestVerificationProgressDelayAndThrottle(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var events []Event
		sink := func(e Event) { events = append(events, e) }
		for range 100 {
			p := newVerificationProgress("small", sink)
			p.update("remote", 1, 1)
			p.update("local", 0, 1)
			p.update("local", 1, 1)
			p.update("done", 0, 0)
		}
		time.Sleep(time.Second)
		synctest.Wait()
		if len(events) != 0 {
			t.Fatalf("fast checks produced %d events", len(events))
		}

		p := newVerificationProgress("slow", sink)
		p.update("remote", 1, 10)
		time.Sleep(verificationInterval)
		synctest.Wait()
		p.update("remote", 2, 10)
		if len(events) != 1 || events[0].CheckedBytes != 1 || events[0].CheckTotal != 10 {
			t.Fatalf("unexpected first snapshot: %+v", events)
		}
		time.Sleep(verificationInterval)
		p.update("remote", 3, 10)
		p.update("done", 0, 0)
		p.update("done", 0, 0)
		if len(events) != 3 || events[1].CheckedBytes != 3 || events[2].CheckStage != "done" {
			t.Fatalf("unexpected events: %+v", events)
		}
	})
}

func TestFullDownloadReasonAndVerificationCleanup(t *testing.T) {
	const blockSize = minManifestBlockSize
	for _, reason := range []string{"full-size", "full-manifest", "full-range-unsupported", "full-read"} {
		t.Run(reason, func(t *testing.T) {
			content := make([]byte, 3*blockSize)
			modTime := time.Unix(1700000000, 0)
			root := t.TempDir()
			path := filepath.Join(root, "file.bin")
			local := content
			if reason == "full-read" {
				local = content[:2*blockSize]
			}
			if err := os.WriteFile(path, local, 0600); err != nil {
				t.Fatal(err)
			}
			content[0] = 1
			if reason == "full-size" {
				content[blockSize] = 1
			}
			var manifests, full, ranges atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Query().Has("manifest") {
					manifests.Add(1)
					switch reason {
					case "full-manifest":
						w.WriteHeader(http.StatusNotFound)
					case "full-read":
						fmt.Fprintln(w, "{\"type\":\"manifest_read_error\"}")
					default:
						writeBlake3Manifest(t, w, "/file.bin", content, modTime, blockSize)
					}
					return
				}
				if r.Header.Get("Range") != "" {
					ranges.Add(1)
					w.WriteHeader(http.StatusRequestedRangeNotSatisfiable)
					return
				}
				full.Add(1)
				w.Write(content)
			}))
			defer server.Close()
			d, err := New(Config{ServerURL: server.URL, SaveDir: root, Resume: true, MaxAttempts: 1, CachedFiles: []FileInfo{{Path: "/file.bin", Size: int64(len(content)), ModTime: modTime}}})
			if err != nil {
				t.Fatal(err)
			}
			var stages []string
			err = d.Start(context.Background(), func(e Event) {
				if e.Type == "verification" {
					stages = append(stages, e.CheckStage)
				}
			})
			if err != nil {
				t.Fatal(err)
			}
			if len(stages) < 2 || !reflect.DeepEqual(stages[len(stages)-2:], []string{reason, "done"}) {
				t.Fatalf("stages %v", stages)
			}
			var wantRanges int32
			if reason == "full-range-unsupported" {
				wantRanges = 1
			}
			if manifests.Load() != 1 || full.Load() != 1 || ranges.Load() != wantRanges {
				t.Fatalf("manifest=%d full=%d range=%d", manifests.Load(), full.Load(), ranges.Load())
			}
			got, err := os.ReadFile(path)
			if err != nil || !reflect.DeepEqual(got, content) {
				t.Fatalf("full file mismatch: %v", err)
			}
		})
	}
}
