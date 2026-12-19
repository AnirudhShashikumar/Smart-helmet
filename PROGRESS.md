# SHELMET P3 — Progress Log

## Current Status
**Live Demo Ready (Local + Pi Orchestration Complete)** — The speed-limit recognition pipeline can be launched from Windows PowerShell in a single command (`python E:\circuitx\run_shelmet_p3.py`) with zero interactive prompts, automatic Raspberry Pi camera startup, a visible native OpenCV display window, and clean local/remote shutdown.

---

## Completed Milestones

### 1. Speed-Limit Detection Model
- Trained custom YOLO weights stored at `E:\circuitx\best.pt` (~64 MB).
- Configured inference in `yolo_p3.py` for local NVIDIA CUDA GPU execution with FP16 half-precision (`device=0`, `half=True`), falling back to CPU automatically if CUDA is unavailable.
- Tuned inference defaults: `IMG_SIZE = 640`, `CONF_THRESHOLD = 0.45`, `YOLO_EVERY_N_FRAMES = 1`.

### 2. Raspberry Pi P3 Camera Stream
- Configured `/home/sidd8080/circuitx/cam_stream.py` on `sidd8080@pihost.local` with the P3 camera profile: **854×480 @ 30 FPS** served as an HTTP MJPEG stream on port **7123** (`/stream.mjpg`).

### 3. Real-Time Viewer & Inference Client (`yolo_p3.py`)
- Implemented a background `LatestFrameReader` thread using OpenCV FFmpeg (`cv2.CAP_FFMPEG`) with `CAP_PROP_BUFFERSIZE = 1` so YOLO always processes the newest frame instead of lagging behind buffered frames.
- Added live bounding-box rendering (`results[0].plot()`), exponential moving average FPS counter, and per-frame YOLO inference latency overlay (`P3 | FPS:... | YOLO:...ms`) in the native `SHELMET P3 + YOLO` OpenCV window.
- Replaced the stale hardcoded IP (`10.61.171.186`) with `http://pihost.local:7123/stream.mjpg` as the default URL.
- Added URL override precedence: `--url` CLI flag > `STREAM_URL` environment variable > default `pihost.local` URL.
- Added clean exit handling for `q`, window close button (`WND_PROP_VISIBLE`), and `Ctrl+C` (`KeyboardInterrupt`), plus a `10ms` wait while awaiting the first frame to prevent CPU busy-spinning.

### 4. One-Command Zero-Prompt Launcher (`run_shelmet_p3.py`)
- Eliminated all interactive `input()` / confirmation prompts and enforced non-interactive SSH (`BatchMode=yes`, `ConnectTimeout=5`, `StrictHostKeyChecking=accept-new`).
- Added upfront IPv4 resolution of `pihost.local` so OpenCV/FFmpeg connects directly by IP without mDNS stalls or DHCP drift failures.
- Added pre-launch remote cleanup (`pkill -TERM -f '[c]am_stream.py'` with `SIGKILL` fallback) so stale Pi camera sessions do not block libcamera/Picamera2.
- Added remote stream startup (`exec python3 -u /home/sidd8080/circuitx/cam_stream.py`) with a background pipe drainer that captures Pi logs for diagnostics without blocking.
- Added TCP port `7123` readiness polling (up to 10s timeout, aborting immediately with Pi logs if the SSH stream process exits early).
- Launched `yolo_p3.py` with inherited desktop/console flags (no `CREATE_NO_WINDOW` or hidden window flags) so the native OpenCV GUI opens immediately.
- Implemented automatic teardown on `q`, window close, or `Ctrl+C`: stops `yolo_p3.py`, cleanly terminates remote `cam_stream.py` on `sidd8080@pihost.local`, and closes the SSH helper process.

---

## Verification Status

| Check | Status | Notes |
| --- | --- | --- |
| Python syntax check (`py_compile`) | Passed | Verified `yolo_p3.py` and `run_shelmet_p3.py` on Python 3.12.10 |
| OpenCV Win32 GUI backend check | Passed | OpenCV 5.0.0 with `WIN32UI: YES` and `WND_PROP_VISIBLE` |
| Static checks (zero `input()`, no hardcoded IP) | Passed | Verified via AST inspection |
| URL override precedence (`--url` > `STREAM_URL` > default) | Passed | Unit tested |
| Loopback TCP readiness polling & early SSH-crash detection | Passed | Verified with live loopback socket |
| Mocked full launch + `q` / `Ctrl+C` teardown flow | Passed | Verified pre-kill, launch flags, and post-kill cleanup |
| End-to-end live Pi hardware run | Pending | Run `python E:\circuitx\run_shelmet_p3.py` on LAN with `pihost.local` powered on |

---

## Next Steps
- Run a live end-to-end test on the LAN with `sidd8080@pihost.local` to verify end-to-end FPS, latency, and detection accuracy on real speed-limit signs.
- Tune `IMG_SIZE` (e.g., `480`) or `YOLO_EVERY_N_FRAMES` (e.g., `2`) in `yolo_p3.py` only if lower latency is needed on target hardware.
- Optionally add speed-limit alert/HUD or telemetry logging once live demo performance is validated.
