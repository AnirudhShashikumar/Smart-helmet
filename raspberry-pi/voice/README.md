# SHELMET Raspberry Pi voice

The Android app calculates the route and schedules spoken prompts. The Raspberry Pi receives the text over authenticated Bluetooth Classic and speaks it with eSpeak NG through its default audio output. The phone needs Internet access for new routes and searches. The voice link and the Pi's speech engine work locally.

The receiver registers its own RFCOMM profile and verifies the phone's Bluetooth address. It runs alongside the existing SmartHelmet GPS and contact receiver. It requires no firmware or camera changes. The app displays the voice link status and continues visual guidance if the Pi is unavailable. Mute, lost GPS, navigation end and disconnect cancel Pi playback. The phone discards queued prompts after five seconds.

## Install and pair

1. On the Raspberry Pi, install BlueZ and eSpeak NG. Connect a speaker or headset, then test it as the same user who will run the service.

   ```sh
   sudo apt-get install bluez espeak-ng
   espeak-ng -v en 'SHELMET voice is ready'
   ```

   Choose the speaker as the Pi's default output. For a PipeWire desktop, use Sound Settings or inspect devices with `wpctl status`. Use an installed voice from `espeak-ng --voices` if you want a different accent.

2. Pair the Android phone with the Pi's **SmartHelmet** Bluetooth device. Keep the existing pairing if it is already working. On the Pi, run `bluetoothctl devices Paired` to find the phone's Bluetooth address and use `bluetoothctl trust PHONE_ADDRESS` for that phone. The voice receiver accepts only the address you specify.
3. Build the receiver from this directory with Go 1.23 or later. Run the first command when building directly on the Pi, or use the second from a workstation to cross-build for a 64-bit Pi.

   ```sh
   go build -o shelmet-pi-voice .
   GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -o shelmet-pi-voice .
   ```

   For a 32-bit ARMv7 Raspberry Pi OS installation, use `GOOS=linux GOARCH=arm GOARM=7 CGO_ENABLED=0`. Copy the built binary to the Pi when cross-building.

4. Run the receiver on the Pi. Replace the example address with the paired phone's address.

   ```sh
   ./shelmet-pi-voice -phone AA:BB:CC:DD:EE:FF -voice en -channel 24
   ```

   Keep the existing SmartHelmet receiver running. If channel 24 is already occupied on that Pi, select an available RFCOMM channel with `-channel`. Android discovers the voice profile by its UUID.

5. In **Live Data**, plan a destination and open **Raspberry Pi audio**. Grant Bluetooth access if Android asks. Start the ride and check for **Raspberry Pi voice ready**. Confirm that a real maneuver plays on the Pi speaker, mute stops it, and ending navigation leaves ride recording active.

## Optional automatic startup

Run these commands on the Pi from this directory under the account that owns the speaker output.

```sh
mkdir -p ~/.local/bin ~/.config/systemd/user ~/.config/shelmet
install -m 0755 shelmet-pi-voice ~/.local/bin/shelmet-pi-voice
install -m 0644 shelmet-pi-voice.service ~/.config/systemd/user/
```

Create `~/.config/shelmet/voice.env` with the paired phone's address and desired voice and channel.

```ini
SHELMET_PHONE_BT_ADDR=AA:BB:CC:DD:EE:FF
SHELMET_VOICE=en
SHELMET_VOICE_CHANNEL=24
```

```sh
systemctl --user daemon-reload
systemctl --user enable --now shelmet-pi-voice.service
journalctl --user -u shelmet-pi-voice.service -f
```

Use the foreground command for initial hardware testing. A Pi running a user audio server needs that audio session available for unattended boot.

## Verification

`go test ./...` exercises the greeting, prompt framing, interruption, mute and disconnect over an in-memory connection. The receiver passed its tests with Go's race detector and cross-built for Linux ARM64 and ARMv7. The Android debug build passed 27 unit tests and seven emulator tests, including the Pi audio setup UI. Physical validation requires the paired Android phone, a Pi running this receiver, and a working speaker.

[BlueZ profile registration](https://raw.githubusercontent.com/bluez/bluez/master/doc/org.bluez.ProfileManager.rst) · [Android Bluetooth connections](https://developer.android.com/develop/connectivity/bluetooth/connect-bluetooth-devices) · [eSpeak NG](https://github.com/espeak-ng/espeak-ng)
