"""One-command launcher for SHELMET P3 live speed-limit recognizer demo.

Starts the Raspberry Pi MJPEG camera stream over SSH (no prompts), waits until
port 7123 is accepting connections, launches yolo_p3.py with its native OpenCV
window visible, and cleanly terminates both local and remote processes on exit
('q' in the OpenCV window, closing the window, or Ctrl+C in PowerShell).
"""

from __future__ import annotations

from collections import deque
import os
from pathlib import Path
import socket
import subprocess
import sys
import threading
import time

# === CONFIG BLOCK (MATCHES P3 PROFILE: 854x480 @ 30 FPS ON PORT 7123) ===
PI_USER = "sidd8080"
PI_HOST = "pihost.local"
PI_TARGET = f"{PI_USER}@{PI_HOST}"
REMOTE_CAM_SCRIPT = "/home/sidd8080/circuitx/cam_stream.py"
REMOTE_CAM_CMD = f"exec python3 -u {REMOTE_CAM_SCRIPT}"
REMOTE_KILL_CMD = (
    "if pkill -TERM -f '[c]am_stream.py' 2>/dev/null; then "
    "sleep 0.5; "
    "pkill -KILL -f '[c]am_stream.py' 2>/dev/null || true; "
    "fi; true"
)
STREAM_PORT = 7123
STREAM_PATH = "/stream.mjpg"
READY_TIMEOUT_SEC = 10.0
POLL_INTERVAL_SEC = 0.2
SSH_CONNECT_TIMEOUT_SEC = 5

SCRIPT_DIR = Path(__file__).resolve().parent
YOLO_SCRIPT = SCRIPT_DIR / "yolo_p3.py"
# ========================================================================


def ssh_base_cmd() -> list[str]:
    return [
        "ssh",
        "-o",
        "BatchMode=yes",
        "-o",
        f"ConnectTimeout={SSH_CONNECT_TIMEOUT_SEC}",
        "-o",
        "StrictHostKeyChecking=accept-new",
        "-o",
        "ServerAliveInterval=5",
        "-o",
        "ServerAliveCountMax=2",
        PI_TARGET,
    ]


def resolve_pi_ip(host: str, port: int) -> str:
    """Resolve host preferring IPv4 so OpenCV/FFmpeg never stalls on mDNS/IPv6."""
    try:
        infos = socket.getaddrinfo(
            host, port, family=socket.AF_INET, type=socket.SOCK_STREAM
        )
        if infos:
            return infos[0][4][0]
    except socket.gaierror:
        pass

    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    return infos[0][4][0]


def format_stream_url(ip_or_host: str, port: int, path: str) -> str:
    host_part = f"[{ip_or_host}]" if ":" in ip_or_host else ip_or_host
    return f"http://{host_part}:{port}{path}"


def kill_remote_cam_stream(timeout_sec: float = 10.0) -> subprocess.CompletedProcess:
    """Stop any running cam_stream.py process on the Raspberry Pi."""
    return subprocess.run(
        ssh_base_cmd() + [REMOTE_KILL_CMD],
        stdin=subprocess.DEVNULL,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout_sec,
    )


def _drain_output(pipe, buffer: deque[str]) -> None:
    try:
        for line in pipe:
            stripped = line.rstrip()
            if stripped:
                buffer.append(stripped)
    except OSError:
        pass
    finally:
        try:
            pipe.close()
        except OSError:
            pass


def start_remote_cam_stream() -> tuple[subprocess.Popen, deque[str]]:
    """Start cam_stream.py over SSH without blocking stdout or hiding YOLO GUI."""
    popen_kwargs: dict = {
        "stdin": subprocess.DEVNULL,
        "stdout": subprocess.PIPE,
        "stderr": subprocess.STDOUT,
        "text": True,
        "encoding": "utf-8",
        "errors": "replace",
    }
    if os.name == "nt":
        # Keep the background SSH helper isolated from console Ctrl+C so teardown
        # handles shutdown cleanly. Never pass CREATE_NO_WINDOW to yolo_p3.py.
        popen_kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP

    proc = subprocess.Popen(ssh_base_cmd() + [REMOTE_CAM_CMD], **popen_kwargs)
    log_lines: deque[str] = deque(maxlen=40)
    reader = threading.Thread(
        target=_drain_output, args=(proc.stdout, log_lines), daemon=True
    )
    reader.start()
    return proc, log_lines


def wait_for_stream(
    host: str,
    port: int,
    ssh_proc: subprocess.Popen,
    timeout_sec: float = READY_TIMEOUT_SEC,
) -> bool:
    """Poll host:port until TCP accepts connections or timeout/process exit."""
    deadline = time.monotonic() + timeout_sec
    while time.monotonic() < deadline:
        if ssh_proc.poll() is not None:
            return False
        remaining = max(0.1, min(1.0, deadline - time.monotonic()))
        try:
            with socket.create_connection((host, port), timeout=remaining):
                return True
        except OSError:
            sleep_for = min(POLL_INTERVAL_SEC, max(0.0, deadline - time.monotonic()))
            if sleep_for > 0:
                time.sleep(sleep_for)
    return False


def stop_local_process(proc: subprocess.Popen | None, graceful_wait: float = 1.5) -> None:
    if proc is None or proc.poll() is not None:
        return
    if graceful_wait > 0:
        try:
            proc.wait(timeout=graceful_wait)
            return
        except (subprocess.TimeoutExpired, KeyboardInterrupt):
            pass

    if proc.poll() is None:
        try:
            proc.terminate()
            proc.wait(timeout=2.0)
        except (OSError, subprocess.TimeoutExpired, KeyboardInterrupt):
            pass

    if proc.poll() is None:
        try:
            proc.kill()
            proc.wait(timeout=2.0)
        except (OSError, subprocess.TimeoutExpired, KeyboardInterrupt):
            pass


def cleanup(
    yolo_proc: subprocess.Popen | None,
    ssh_proc: subprocess.Popen | None,
    remote_started: bool,
) -> None:
    """Cleanly terminate local YOLO process, remote cam_stream.py, and SSH session."""
    print("[shelmet] Cleaning up local and remote processes...", flush=True)
    stop_local_process(yolo_proc, graceful_wait=1.5)

    if remote_started:
        try:
            res = kill_remote_cam_stream(timeout_sec=8.0)
            if res.returncode != 0 and res.stderr.strip():
                print(
                    f"[shelmet] Remote cleanup warning: {res.stderr.strip()}",
                    file=sys.stderr,
                    flush=True,
                )
        except (OSError, subprocess.SubprocessError, KeyboardInterrupt) as exc:
            print(
                f"[shelmet] Remote cleanup warning: {exc}",
                file=sys.stderr,
                flush=True,
            )

    stop_local_process(ssh_proc, graceful_wait=1.0)


def main() -> int:
    if not YOLO_SCRIPT.is_file():
        print(f"[shelmet] Missing YOLO script: {YOLO_SCRIPT}", file=sys.stderr)
        return 1

    try:
        pi_ip = resolve_pi_ip(PI_HOST, STREAM_PORT)
    except socket.gaierror as exc:
        print(
            f"[shelmet] Could not resolve {PI_HOST}: {exc}",
            file=sys.stderr,
            flush=True,
        )
        return 1

    stream_url = format_stream_url(pi_ip, STREAM_PORT, STREAM_PATH)
    print(f"[shelmet] Resolved {PI_HOST} -> {pi_ip}", flush=True)

    ssh_proc: subprocess.Popen | None = None
    yolo_proc: subprocess.Popen | None = None
    remote_started = False

    try:
        print(f"[shelmet] Stopping any stale cam_stream.py on {PI_TARGET}...", flush=True)
        pre_kill = kill_remote_cam_stream(timeout_sec=10.0)
        if pre_kill.returncode != 0:
            err = pre_kill.stderr.strip() or pre_kill.stdout.strip() or f"exit {pre_kill.returncode}"
            print(
                f"[shelmet] SSH connection to {PI_TARGET} failed: {err}",
                file=sys.stderr,
                flush=True,
            )
            return 1

        print(f"[shelmet] Starting {REMOTE_CAM_SCRIPT} on {PI_TARGET}...", flush=True)
        ssh_proc, ssh_logs = start_remote_cam_stream()
        remote_started = True

        print(
            f"[shelmet] Waiting for stream on {pi_ip}:{STREAM_PORT} "
            f"(timeout {READY_TIMEOUT_SEC:.0f}s)...",
            flush=True,
        )
        if not wait_for_stream(pi_ip, STREAM_PORT, ssh_proc, timeout_sec=READY_TIMEOUT_SEC):
            if ssh_proc.poll() is not None:
                print(
                    f"[shelmet] Remote cam_stream.py exited early (code {ssh_proc.returncode}).",
                    file=sys.stderr,
                    flush=True,
                )
            else:
                print(
                    f"[shelmet] Timed out waiting for {pi_ip}:{STREAM_PORT} to open.",
                    file=sys.stderr,
                    flush=True,
                )
            if ssh_logs:
                print("[shelmet] Remote output:", file=sys.stderr, flush=True)
                for line in ssh_logs:
                    print(f"  {line}", file=sys.stderr, flush=True)
            return 1

        print(f"[shelmet] Stream ready! Launching {YOLO_SCRIPT.name} ({stream_url})...", flush=True)
        yolo_env = os.environ.copy()
        yolo_env["STREAM_URL"] = stream_url

        # Launch with inherited desktop/console (no CREATE_NO_WINDOW or hidden flags)
        # so cv2.imshow("SHELMET P3 + YOLO", ...) opens visibly.
        yolo_proc = subprocess.Popen(
            [sys.executable, str(YOLO_SCRIPT), "--url", stream_url],
            cwd=str(SCRIPT_DIR),
            env=yolo_env,
        )

        # Poll wait() with a short timeout so Ctrl+C is delivered promptly on Windows.
        while yolo_proc.poll() is None:
            try:
                yolo_proc.wait(timeout=0.25)
            except subprocess.TimeoutExpired:
                pass

        return yolo_proc.returncode or 0

    except KeyboardInterrupt:
        print("\n[shelmet] Interrupted (Ctrl+C).", flush=True)
        return 0
    finally:
        cleanup(yolo_proc, ssh_proc, remote_started)


if __name__ == "__main__":
    raise SystemExit(main())
