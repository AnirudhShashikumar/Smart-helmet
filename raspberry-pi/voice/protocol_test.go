package main

import (
	"bufio"
	"context"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

func TestDecode(t *testing.T) {
	for _, tc := range []struct {
		line string
		kind commandKind
		text string
	}{
		{"PING", ping, ""},
		{"STOP", stop, ""},
		{"SPEAK Turn left onto MG Road", speak, "Turn left onto MG Road"},
		{"SPEAK ಮುಂದೆ ತಿರುಗಿ", speak, "ಮುಂದೆ ತಿರುಗಿ"},
		{"SPEAK STOP", speak, "STOP"},
		{"SPEAK hello\x00world", invalid, ""},
		{"SPEAK \xff", invalid, ""},
		{"SPEAK " + strings.Repeat("a", maxFrame), invalid, ""},
		{"LOC:12.9700,77.5900", invalid, ""},
	} {
		if kind, text := decode(tc.line); kind != tc.kind || text != tc.text {
			t.Errorf("decode(%q) got (%v, %q)", tc.line, kind, text)
		}
	}
}

func TestSessionGreetingLatestPromptMuteAndDisconnect(t *testing.T) {
	pair, phone := net.Pipe()
	t.Cleanup(func() { _ = phone.Close() })
	_ = phone.SetDeadline(time.Now().Add(3 * time.Second))

	started := make(chan string, 3)
	stopped := make(chan string, 3)
	session := newVoiceSession(pair, func(ctx context.Context, text string) {
		started <- text
		<-ctx.Done()
		stopped <- text
	})
	finished := make(chan error, 1)
	go func() { finished <- session.serve() }()

	line, err := bufio.NewReader(phone).ReadString('\n')
	if err != nil || line != ready {
		t.Fatalf("greeting = %q, %v", line, err)
	}
	send := func(line string) {
		t.Helper()
		if _, err := io.WriteString(phone, line+"\n"); err != nil {
			t.Fatal(err)
		}
	}
	want := func(events <-chan string, text string) {
		t.Helper()
		select {
		case got := <-events:
			if got != text {
				t.Fatalf("event = %q, want %q", got, text)
			}
		case <-time.After(time.Second):
			t.Fatalf("missing event %q", text)
		}
	}
	send("SPEAK Turn left")
	want(started, "Turn left")
	send("SPEAK Turn right")
	want(stopped, "Turn left")
	want(started, "Turn right")
	send("STOP")
	want(stopped, "Turn right")
	send("PING")
	send("SPEAK You have arrived")
	want(started, "You have arrived")
	_ = phone.Close()
	want(stopped, "You have arrived")
	select {
	case err := <-finished:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("connection should finish after disconnect")
	}
}
