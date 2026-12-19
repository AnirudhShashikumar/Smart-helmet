import argparse
import os
import threading
import time
import cv2
import torch
from ultralytics import YOLO

# === CONFIG BLOCK (MATCHES P3 STREAM) ===
DEFAULT_STREAM_URL = "http://pihost.local:7123/stream.mjpg"
STREAM_URL = os.environ.get("STREAM_URL", DEFAULT_STREAM_URL)
WEIGHTS_PATH = r"E:\circuitx\best.pt"
CONF_THRESHOLD = 0.45
IMG_SIZE = 640              # Try 480 for even lower latency
YOLO_EVERY_N_FRAMES = 1     # Set to 2 or 3 if GPU inference lags behind stream
WINDOW_NAME = "SHELMET P3 + YOLO"
# =========================================


class LatestFrameReader:
    def __init__(self, url: str):
        self.url = url
        self.cap = cv2.VideoCapture(url, cv2.CAP_FFMPEG)
        self.cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        self.lock = threading.Lock()
        self.frame = None
        self.frame_id = 0
        self.running = True
        self.thread = threading.Thread(target=self._loop, daemon=True)
        self.thread.start()

    def _loop(self):
        while self.running:
            if not self.cap.isOpened():
                time.sleep(0.2)
                self.cap.open(self.url, cv2.CAP_FFMPEG)
                continue
            ok, frame = self.cap.read()
            if not ok or frame is None:
                time.sleep(0.005)
                continue
            with self.lock:
                self.frame = frame
                self.frame_id += 1

    def read_latest(self):
        with self.lock:
            return self.frame_id, None if self.frame is None else self.frame.copy()

    def stop(self):
        self.running = False
        self.thread.join(timeout=1.0)
        self.cap.release()


def parse_args():
    parser = argparse.ArgumentParser(description="SHELMET P3 live YOLO viewer")
    parser.add_argument(
        "--url",
        default=os.environ.get("STREAM_URL", DEFAULT_STREAM_URL),
        help="MJPEG stream URL (overrides STREAM_URL env var and default)",
    )
    return parser.parse_args()


def _window_closed(window_name: str) -> bool:
    try:
        return cv2.getWindowProperty(window_name, cv2.WND_PROP_VISIBLE) < 1
    except cv2.error:
        return False


def main(stream_url: str | None = None):
    if stream_url is None:
        stream_url = parse_args().url

    device = 0 if torch.cuda.is_available() else "cpu"
    use_half = device == 0
    model = YOLO(WEIGHTS_PATH)

    reader = LatestFrameReader(stream_url)
    last_seen_id = -1
    last_boxes_frame = None
    infer_ms = 0.0
    fps_ema = 0.0
    prev_t = time.perf_counter()
    window_shown = False

    print(f"Connected to {stream_url} | device={device} half={use_half}", flush=True)

    try:
        while True:
            frame_id, frame = reader.read_latest()
            if frame is None or frame_id == last_seen_id:
                if frame is None:
                    time.sleep(0.01)
                if cv2.waitKey(1) & 0xFF == ord("q"):
                    break
                if window_shown and _window_closed(WINDOW_NAME):
                    break
                continue

            last_seen_id = frame_id
            run_infer = (frame_id % YOLO_EVERY_N_FRAMES == 0)

            if run_infer:
                t0 = time.perf_counter()
                results = model.predict(
                    source=frame,
                    imgsz=IMG_SIZE,
                    conf=CONF_THRESHOLD,
                    device=device,
                    half=use_half,
                    verbose=False,
                )
                infer_ms = (time.perf_counter() - t0) * 1000.0
                last_boxes_frame = results[0].plot()
                display = last_boxes_frame
            else:
                display = last_boxes_frame if last_boxes_frame is not None else frame

            now = time.perf_counter()
            inst_fps = 1.0 / max(now - prev_t, 1e-6)
            prev_t = now
            fps_ema = inst_fps if fps_ema == 0.0 else (0.9 * fps_ema + 0.1 * inst_fps)

            cv2.putText(
                display,
                f"P3 | FPS:{fps_ema:.1f} | YOLO:{infer_ms:.1f}ms",
                (10, 24),
                cv2.FONT_HERSHEY_SIMPLEX,
                0.65,
                (0, 255, 0),
                2,
            )
            cv2.imshow(WINDOW_NAME, display)
            window_shown = True

            if cv2.waitKey(1) & 0xFF == ord("q"):
                break
            if _window_closed(WINDOW_NAME):
                break
    except KeyboardInterrupt:
        pass
    finally:
        reader.stop()
        cv2.destroyAllWindows()


if __name__ == "__main__":
    main()