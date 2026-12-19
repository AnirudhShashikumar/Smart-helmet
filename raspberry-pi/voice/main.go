// SHELMET voice receiver. BlueZ owns pairing and passes the authorized RFCOMM socket.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"os"
	"os/exec"
	"os/signal"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/godbus/dbus/v5"
)

const (
	voiceUUID        = "8e93e359-4a34-41ee-9f85-3404fd620b8b"
	profilePath      = dbus.ObjectPath("/org/shelmet/Voice")
	profileInterface = "org.bluez.Profile1"
)

type rfcomm struct {
	*os.File
}

func (r rfcomm) Close() error {
	// Interrupt a blocking read on the descriptor received from BlueZ.
	_ = syscall.Shutdown(int(r.Fd()), syscall.SHUT_RDWR)
	return r.File.Close()
}

type profile struct {
	bluezOwner  string
	phoneSuffix string
	render      func(context.Context, string)
	cancel      context.CancelFunc
	lock        sync.Mutex
	current     *voiceSession
}

func (p *profile) NewConnection(sender dbus.Sender, device dbus.ObjectPath, fd dbus.UnixFD,
	_ map[string]dbus.Variant) *dbus.Error {
	file := os.NewFile(uintptr(fd), "shelmet-voice")
	if file == nil {
		return dbus.NewError("org.bluez.Error.Rejected", []any{"Invalid RFCOMM descriptor"})
	}
	if string(sender) != p.bluezOwner || !strings.HasSuffix(string(device), p.phoneSuffix) {
		_ = file.Close()
		return dbus.NewError("org.bluez.Error.Rejected", []any{"Phone is outside the voice allowlist"})
	}

	link := newVoiceSession(rfcomm{file}, p.render)
	p.lock.Lock()
	if p.current != nil {
		p.current.close()
	}
	p.current = link
	p.lock.Unlock()

	go func() {
		log.Print("Authorized phone connected to SHELMET voice")
		if err := link.serve(); err != nil && !errors.Is(err, os.ErrClosed) {
			log.Print("SHELMET voice connection ended")
		}
		p.lock.Lock()
		if p.current == link {
			p.current = nil
		}
		p.lock.Unlock()
	}()
	return nil
}

func (p *profile) RequestDisconnection(sender dbus.Sender, device dbus.ObjectPath) *dbus.Error {
	if string(sender) != p.bluezOwner || !strings.HasSuffix(string(device), p.phoneSuffix) {
		return dbus.NewError("org.bluez.Error.Rejected", []any{"Unexpected profile caller"})
	}
	p.disconnect()
	return nil
}

func (p *profile) Release(sender dbus.Sender) *dbus.Error {
	if string(sender) != p.bluezOwner {
		return dbus.NewError("org.bluez.Error.Rejected", []any{"Unexpected profile caller"})
	}
	p.cancel()
	return nil
}

func (p *profile) disconnect() {
	p.lock.Lock()
	defer p.lock.Unlock()
	if p.current != nil {
		p.current.close()
		p.current = nil
	}
}

func run(ctx context.Context, phone string, channel uint16, render func(context.Context, string)) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()

	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return fmt.Errorf("connect to system D-Bus: %w", err)
	}
	defer conn.Close()

	manager := conn.Object("org.bluez", "/org/bluez")
	lookup, finish := context.WithTimeout(ctx, 5*time.Second)
	defer finish()
	var owner string
	if err := conn.BusObject().CallWithContext(lookup, "org.freedesktop.DBus.GetNameOwner", 0,
		"org.bluez").Store(&owner); err != nil {
		return fmt.Errorf("BlueZ is not running: %w", err)
	}
	if err := conn.AddMatchSignal(
		dbus.WithMatchSender("org.freedesktop.DBus"),
		dbus.WithMatchInterface("org.freedesktop.DBus"),
		dbus.WithMatchMember("NameOwnerChanged"),
		dbus.WithMatchArg(0, "org.bluez"),
	); err != nil {
		return fmt.Errorf("watch BlueZ: %w", err)
	}
	signals := make(chan *dbus.Signal, 4)
	conn.Signal(signals)
	defer conn.RemoveSignal(signals)

	p := &profile{
		bluezOwner:  owner,
		phoneSuffix: "/dev_" + strings.ReplaceAll(strings.ToUpper(phone), ":", "_"),
		render:      render,
		cancel:      cancel,
	}
	if err := conn.Export(p, profilePath, profileInterface); err != nil {
		return err
	}
	options := map[string]dbus.Variant{
		"Name":                  dbus.MakeVariant("SHELMET Navigation Voice"),
		"Role":                  dbus.MakeVariant("server"),
		"Channel":               dbus.MakeVariant(channel),
		"RequireAuthentication": dbus.MakeVariant(true),
		"RequireAuthorization":  dbus.MakeVariant(true),
	}
	if err := manager.CallWithContext(lookup, "org.bluez.ProfileManager1.RegisterProfile", 0,
		profilePath, voiceUUID, options).Err; err != nil {
		return fmt.Errorf("register SHELMET voice profile: %w", err)
	}
	defer p.disconnect()
	log.Print("SHELMET Pi voice listening for the paired phone")

	select {
	case <-ctx.Done():
		return nil
	case <-conn.Context().Done():
		return errors.New("system D-Bus connection ended")
	case <-signals:
		return errors.New("BlueZ restarted")
	}
}

func speaker(path, voice string) func(context.Context, string) {
	return func(ctx context.Context, text string) {
		ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
		defer cancel()
		command := exec.CommandContext(ctx, path, "-v", voice, "--stdin")
		command.Stdin = strings.NewReader(text + "\n")
		if err := command.Run(); err != nil && ctx.Err() == nil {
			log.Print("Speech playback failed. Check the Pi audio output and eSpeak NG voice.")
		}
	}
}

func main() {
	phone := flag.String("phone", "", "Bluetooth address of the paired Android phone")
	channel := flag.Uint("channel", 24, "Unoccupied RFCOMM channel (1–30)")
	voice := flag.String("voice", "en", "Installed eSpeak NG language or voice")
	flag.Parse()
	if !regexp.MustCompile(`(?i)^([0-9a-f]{2}:){5}[0-9a-f]{2}$`).MatchString(*phone) {
		log.Fatal("Set -phone to the Bluetooth address of the paired Android phone.")
	}
	if *channel == 0 || *channel > 30 {
		log.Fatal("The RFCOMM channel must be between 1 and 30.")
	}
	if !regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_+.-]{0,39}$`).MatchString(*voice) {
		log.Fatal("Set -voice to an installed eSpeak NG voice ID.")
	}
	path, err := exec.LookPath("espeak-ng")
	if err != nil {
		log.Fatal("Install eSpeak NG before starting SHELMET voice.")
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	if err := run(ctx, *phone, uint16(*channel), speaker(path, *voice)); err != nil {
		log.Fatal(err)
	}
}
