package main

import (
	"bufio"
	"context"
	"io"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	ready       = "SHELMET/1 READY\n"
	linkTimeout = 14 * time.Second
	maxFrame    = 2048
)

type commandKind int

const (
	invalid commandKind = iota
	ping
	stop
	speak
)

func decode(line string) (commandKind, string) {
	switch line {
	case "PING":
		return ping, ""
	case "STOP":
		return stop, ""
	}
	text, isSpeech := strings.CutPrefix(line, "SPEAK ")
	if !isSpeech || len(line) >= maxFrame || !utf8.ValidString(text) ||
		strings.TrimSpace(text) == "" || strings.ContainsFunc(text, unicode.IsControl) {
		return invalid, ""
	}
	return speak, text
}

type voiceSession struct {
	stream io.ReadWriteCloser
	render func(context.Context, string)
	ctx    context.Context
	cancel context.CancelFunc
	once   sync.Once
}

func newVoiceSession(stream io.ReadWriteCloser, render func(context.Context, string)) *voiceSession {
	ctx, cancel := context.WithCancel(context.Background())
	return &voiceSession{stream: stream, render: render, ctx: ctx, cancel: cancel}
}

func (s *voiceSession) close() {
	s.once.Do(func() {
		s.cancel()
		_ = s.stream.Close()
	})
}

func (s *voiceSession) serve() error {
	defer s.close()
	watchdog := time.AfterFunc(linkTimeout, s.close)
	defer watchdog.Stop()

	if _, err := io.WriteString(s.stream, ready); err != nil {
		return err
	}

	var stopPlaying context.CancelFunc
	var playbackDone chan struct{}
	stopSpeech := func() {
		if stopPlaying != nil {
			stopPlaying()
			<-playbackDone
			stopPlaying = nil
		}
	}
	defer stopSpeech()
	input := bufio.NewScanner(s.stream)
	input.Buffer(make([]byte, 512), maxFrame)
	for input.Scan() {
		if s.ctx.Err() != nil {
			break
		}
		kind, text := decode(input.Text())
		if kind == invalid {
			continue
		}
		watchdog.Reset(linkTimeout)
		switch kind {
		case stop:
			stopSpeech()
		case speak:
			stopSpeech()
			ctx, cancel := context.WithCancel(s.ctx)
			done := make(chan struct{})
			stopPlaying, playbackDone = cancel, done
			go func() {
				defer close(done)
				if ctx.Err() == nil {
					s.render(ctx, text)
				}
			}()
		}
	}
	return input.Err()
}
