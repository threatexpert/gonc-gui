package tunengine

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

func TestWarnBurstReportsFirstAndIdleSummary(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		lines := make(chan string, 32)
		w := &flowWarnings{window: 10 * time.Second, logf: func(format string, args ...any) {
			lines <- fmt.Sprintf(format, args...)
		}}
		w.report(context.Canceled)
		w.report(net.ErrClosed)
		w.report(io.EOF)
		var workers sync.WaitGroup
		for i := 0; i < 30; i++ {
			workers.Add(1)
			go func() {
				defer workers.Done()
				w.report(&net.OpError{Op: "dial", Net: "tcp", Err: errors.New("refused")})
			}()
		}
		workers.Wait()
		for _, want := range []string{"EOF", "refused", "dial: 29 additional failures"} {
			select {
			case line := <-lines:
				if !strings.Contains(line, want) {
					t.Fatalf("expected %q in %q", want, line)
				}
			case <-time.After(11 * time.Second):
				t.Fatalf("missing %q", want)
			}
		}
		w.report(io.EOF)
		if line := <-lines; !strings.Contains(line, "EOF") {
			t.Fatal(line)
		}
	})
}
