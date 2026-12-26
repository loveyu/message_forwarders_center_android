package main

import (
	"context"
	"errors"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func TestCtxFdReaderCancelsPromptlyWithoutNonblockMutation(t *testing.T) {
	var fds [2]int
	if err := unix.Pipe2(fds[:], unix.O_CLOEXEC); err != nil {
		t.Fatalf("pipe2 failed: %v", err)
	}
	defer unix.Close(fds[0])
	defer unix.Close(fds[1])

	ctx, cancel := context.WithCancel(context.Background())
	reader, err := newCtxFdReader(ctx, fds[0])
	if err != nil {
		t.Fatalf("newCtxFdReader failed: %v", err)
	}
	defer reader.Close()

	errCh := make(chan error, 1)
	go func() {
		buf := make([]byte, 32)
		_, rErr := reader.Read(buf)
		errCh <- rErr
	}()

	time.Sleep(30 * time.Millisecond)
	cancel()

	select {
	case rErr := <-errCh:
		if !errors.Is(rErr, context.Canceled) {
			t.Fatalf("expected context.Canceled, got %v", rErr)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("Read did not unblock after ctx cancel")
	}

	flags, err := unix.FcntlInt(uintptr(fds[0]), unix.F_GETFL, 0)
	if err != nil {
		t.Fatalf("F_GETFL failed: %v", err)
	}
	if flags&unix.O_NONBLOCK != 0 {
		t.Fatal("ctxFdReader unexpectedly set O_NONBLOCK on shared fd")
	}
}
