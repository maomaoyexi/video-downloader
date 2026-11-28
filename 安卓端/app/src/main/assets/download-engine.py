# Keep yt-dlp and its native helpers in one process group. The Android host
# retains the control pipe while the request is alive, including in background.
import os
import select
import signal
import subprocess
import sys


def main():
    if select.select([0], [], [], 0)[0]:
        return 130
    engine = subprocess.Popen(
        [sys.executable, *sys.argv[1:]], stdin=subprocess.DEVNULL,
        start_new_session=True,
    )
    try:
        while True:
            if select.select([0], [], [], 0.1)[0]:
                return 130
            # Keep the child's PID reserved until its whole group has stopped.
            result = os.waitid(os.P_PID, engine.pid, os.WEXITED | os.WNOHANG | os.WNOWAIT)
            if result is not None:
                return result.si_status if result.si_code == os.CLD_EXITED else 128 + result.si_status
    finally:
        try:
            os.killpg(engine.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        engine.wait()


raise SystemExit(main())
