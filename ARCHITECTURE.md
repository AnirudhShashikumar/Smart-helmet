# SHELMET P3 — System Architecture & Connections

## Overview

SHELMET P3 uses a two-node split architecture for low-latency speed-limit sign detection:

1. **Edge Camera Node (Raspberry Pi — `sidd8080@pihost.local`)**: Captures video using the P3 camera profile (`854×480` @ 30 FPS) and serves a lightweight HTTP MJPEG stream on TCP port `7123`.
2. **Inference & Display Node (Windows Workstation — `E:\circuitx`)**: Orchestrates the Pi stream over SSH, pulls the latest MJPEG frame on a background thread, runs CUDA FP16 YOLO inference with `best.pt`, and displays live annotated video in a native OpenCV Win32 window.

---

## System Architecture

```mermaid
flowchart LR
    subgraph Pi["Raspberry Pi (sidd8080@pihost.local)"]
        Cam["Pi Camera Module<br/>P3 Profile: 854x480 @ 30 FPS"]
        Stream["/home/sidd8080/circuitx/cam_stream.py<br/>HTTP MJPEG Server (:7123/stream.mjpg)"]
        Cam --> Stream
    end

    subgraph PC["Windows Workstation (E:\\circuitx)"]
        Launcher["run_shelmet_p3.py<br/>One-Command Orchestrator"]
        subgraph YoloProc["yolo_p3.py (Local Subprocess)"]
            Reader["LatestFrameReader Thread<br/>cv2.VideoCapture (CAP_FFMPEG, buf=1)"]
            Infer["YOLO Inference Engine<br/>best.pt (CUDA FP16, imgsz=640)"]
            GUI["Native OpenCV Window<br/>'SHELMET P3 + YOLO' (Win32UI)"]
            Reader --> Infer --> GUI
        end
    end

    Launcher -- "1. mDNS IPv4 Lookup<br/>pihost.local -> IP" --> Pi
    Launcher -- "2. SSH Control (TCP 22, BatchMode=yes)<br/>Pre-kill, Start, & Teardown" --> Stream
    Launcher -- "3. TCP Readiness Poll<br/>IP:7123 (up to 10s)" --> Stream
    Launcher -- "4. Launch Local GUI<br/>--url & STREAM_URL" --> YoloProc
    Stream -- "5. Live MJPEG Video<br/>HTTP TCP 7123 (/stream.mjpg)" --> Reader
```

---

## Launch & Teardown Lifecycle

```mermaid
sequenceDiagram
    actor User as User (PowerShell)
    participant Run as run_shelmet_p3.py
    participant Pi as pihost.local (SSH :22)
    participant Cam as cam_stream.py (:7123)
    participant Yolo as yolo_p3.py (OpenCV + CUDA)

    User->>Run: python E:\circuitx\run_shelmet_p3.py
    Run->>Run: Resolve pihost.local -> IPv4
    Run->>Pi: SSH pre-kill (pkill -TERM / -KILL '[c]am_stream.py')
    Pi-->>Run: Exit 0 (stale camera cleared)

    Run->>Pi: SSH start (exec python3 -u /home/sidd8080/circuitx/cam_stream.py)
    Pi->>Cam: Launch P3 MJPEG server (854x480 @ 30 FPS)

    loop Poll every 0.2s (max 10s)
        Run->>Cam: TCP connect IP:7123
        Cam-->>Run: Connection accepted
    end

    Run->>Yolo: Spawn local Python (--url http://IP:7123/stream.mjpg)
    activate Yolo
    Cam-->>Yolo: Continuous MJPEG frames
    Yolo->>User: Display native 'SHELMET P3 + YOLO' window

    alt User presses 'q' or closes OpenCV window
        User->>Yolo: Close signal
        Yolo-->>Run: Clean exit (destroyAllWindows, reader.stop)
    else User presses Ctrl+C in PowerShell
        User->>Run: SIGINT / KeyboardInterrupt
        Run->>Yolo: Wait 1.5s, then terminate/kill if needed
    end
    deactivate Yolo

    Run->>Pi: SSH cleanup (pkill -TERM / -KILL '[c]am_stream.py')
    Pi->>Cam: Stop camera & release hardware
    Run->>Run: Close SSH helper process & exit
```

---

## Network & Protocol Connections

| Connection | Source -> Destination | Protocol / Port | Purpose | Configuration / Flags |
| --- | --- | --- | --- | --- |
| **mDNS Name Resolution** | Windows -> LAN (`pihost.local`) | UDP 5353 / OS Resolver | Resolves `pihost.local` to IPv4 once at startup to prevent OpenCV FFmpeg mDNS stalls and handle DHCP IP changes | `socket.getaddrinfo(..., AF_INET)` with IPv6 fallback |
| **SSH Control Channel** | `run_shelmet_p3.py` -> `sidd8080@pihost.local` | SSH / TCP 22 | Kills stale stream, starts `cam_stream.py`, and cleans up on exit | Key-based auth (`-o BatchMode=yes`, `ConnectTimeout=5`, `StrictHostKeyChecking=accept-new`, `ServerAliveInterval=5`, `ServerAliveCountMax=2`) |
| **Stream Readiness Probe** | `run_shelmet_p3.py` -> `<pi_ip>:7123` | TCP 7123 | Confirms MJPEG server is listening before launching `yolo_p3.py` | Polls every `0.2s` up to `10.0s`; aborts immediately if SSH process exits |
| **MJPEG Video Stream** | `<pi_ip>:7123/stream.mjpg` -> `yolo_p3.py` | HTTP / TCP 7123 | Live `854×480` @ 30 FPS video feed | `cv2.VideoCapture(url, cv2.CAP_FFMPEG)` with `CAP_PROP_BUFFERSIZE=1` |
| **Local Process Control** | `run_shelmet_p3.py` -> `yolo_p3.py` | Local IPC / Subprocess | Launches viewer with resolved stream URL and inherited Win32 desktop | `sys.executable`, `--url`, `STREAM_URL` env var; **no** `CREATE_NO_WINDOW` or hidden flags |

---

## Component Breakdown

| File / Path | Host | Responsibility |
| --- | --- | --- |
| `/home/sidd8080/circuitx/cam_stream.py` | Raspberry Pi (`pihost.local`) | Captures camera frames at `854×480` @ 30 FPS and serves `/stream.mjpg` on port `7123`. |
| `E:\circuitx\run_shelmet_p3.py` | Windows PC | Zero-prompt orchestrator: resolves Pi IP, clears stale remote streams, launches `cam_stream.py` via SSH, polls port `7123`, starts `yolo_p3.py` visibly, and guarantees full local + remote teardown. |
| `E:\circuitx\yolo_p3.py` | Windows PC | Threaded MJPEG frame reader (`LatestFrameReader`), CUDA FP16 YOLO inference, FPS/latency HUD rendering, and native OpenCV display loop (`SHELMET P3 + YOLO`). |
| `E:\circuitx\best.pt` | Windows PC | Trained YOLO speed-limit sign detection model weights (~64 MB). |

---

## Configuration Reference

### Launcher (`run_shelmet_p3.py`)
- `PI_USER = "sidd8080"` / `PI_HOST = "pihost.local"`
- `REMOTE_CAM_SCRIPT = "/home/sidd8080/circuitx/cam_stream.py"`
- `STREAM_PORT = 7123` / `STREAM_PATH = "/stream.mjpg"`
- `READY_TIMEOUT_SEC = 10.0` / `POLL_INTERVAL_SEC = 0.2`
- `SSH_CONNECT_TIMEOUT_SEC = 5`

### Viewer & Inference (`yolo_p3.py`)
- `DEFAULT_STREAM_URL = "http://pihost.local:7123/stream.mjpg"` (overridden by `STREAM_URL` env var or `--url`)
- `WEIGHTS_PATH = r"E:\circuitx\best.pt"`
- `CONF_THRESHOLD = 0.45`
- `IMG_SIZE = 640`
- `YOLO_EVERY_N_FRAMES = 1`
- `WINDOW_NAME = "SHELMET P3 + YOLO"`
- Device selection: `device = 0` with `half = True` (CUDA FP16) when `torch.cuda.is_available()`, else CPU.

---

## Running & Stopping

```powershell
# One-command instant launch (zero prompts)
python E:\circuitx\run_shelmet_p3.py

# Optional: run viewer standalone against a custom stream URL
python E:\circuitx\yolo_p3.py --url http://pihost.local:7123/stream.mjpg
```

- **Stop cleanly**: Press `q` in the `SHELMET P3 + YOLO` window, click the window's close (`X`) button, or press `Ctrl+C` in PowerShell. Both `yolo_p3.py` and the remote `cam_stream.py` process on `pihost.local` will terminate automatically.
