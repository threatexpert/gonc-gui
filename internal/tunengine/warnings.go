package tunengine

import (
	"context"
	"errors"
	"io"
	"net"
	"sync"
	"time"
)

// Each session holds a bounded set of failure classes. A single timer flushes
// a burst even if all traffic has stopped by the end of the window.
type flowWarnings struct {
	mu     sync.Mutex
	window time.Duration
	logf   func(string, ...any)
	count  map[string]uint64
}

func (w *flowWarnings) report(err error) {
	if err == nil || errors.Is(err, net.ErrClosed) || errors.Is(err, context.Canceled) {
		return
	}
	kind := "forwarding"
	var timeout net.Error
	var op *net.OpError
	switch {
	case errors.As(err, &timeout) && timeout.Timeout():
		kind = "timeout"
	case errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		kind = "peer closed"
	case errors.As(err, &op):
		switch op.Op {
		case "dial", "read", "write":
			kind = op.Op
		}
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.count == nil {
		w.count = make(map[string]uint64)
		time.AfterFunc(w.window, w.flush)
	}
	w.count[kind]++
	if w.count[kind] == 1 {
		w.logf("[FlowRelay] %v", err)
	}
}

func (w *flowWarnings) flush() {
	w.mu.Lock()
	counts := w.count
	w.count = nil
	w.mu.Unlock()
	for kind, count := range counts {
		if count > 1 {
			w.logf("[FlowRelay] %s: %d additional failures in %s", kind, count-1, w.window)
		}
	}
}
