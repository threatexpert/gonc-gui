package httpdownload

import (
	"fmt"
	"testing"
	"time"
)

func TestFilterFilesNestedIncludeExclude(t *testing.T) {
	files := []FileInfo{
		{Path: "/photos/a.jpg"},
		{Path: "/photos/raw/skip.dng"},
		{Path: "/photos/raw/keep.dng"},
		{Path: "/photos2/a.jpg"},
	}

	got := filterFiles(files, []string{"/photos", "/photos/raw/keep.dng"}, []string{"/photos/raw"})
	if len(got) != 2 || got[0].Path != "/photos/a.jpg" || got[1].Path != "/photos/raw/keep.dng" {
		t.Fatalf("filtered = %+v, want /photos/a.jpg and /photos/raw/keep.dng", got)
	}
}

func TestFilterFilesFiveThousandSelectedPaths(t *testing.T) {
	const total = 5000
	files := make([]FileInfo, total)
	include := make([]string, total)
	for i := 0; i < total; i++ {
		p := fmt.Sprintf("/camera/IMG_%04d.jpg", i)
		files[i] = FileInfo{Path: p, Name: fmt.Sprintf("IMG_%04d.jpg", i), Size: 1024}
		include[i] = p
	}

	start := time.Now()
	got := filterFiles(files, include, []string{"/camera/IMG_0001.jpg"})
	elapsed := time.Since(start)

	if len(got) != total-1 {
		t.Fatalf("filtered count = %d, want %d", len(got), total-1)
	}
	if elapsed > time.Second {
		t.Fatalf("filterFiles took too long for 5000 selected paths: %v", elapsed)
	}
}
