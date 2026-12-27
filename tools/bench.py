"""Cold-start and scroll speed test on a connected device. Usage: python tools/bench.py <adb-serial> [runs]
Other modes: "jumps [new]" (blank time after jumping far), "cost" (work and memory after opening).

Starts are measured one after another on purpose: parallel starts would skew each other.
"""
import os, re, statistics, subprocess, sys, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ADB = os.path.join(os.environ["LOCALAPPDATA"], "Android", "Sdk", "platform-tools", "adb.exe")
SERIAL, RUNS = sys.argv[1], int(sys.argv[2]) if sys.argv[2:] and sys.argv[2].isdigit() else 3
PKG, DIR = "dev.pdfviewer", "/sdcard/Download/pdf-speedtest"
FILES = ["small.pdf", "long.pdf", "scan.pdf", "vector.pdf"]
ids = {}


def adb(*args):
    return subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True, encoding="utf-8", errors="replace").stdout


def sh(cmd):
    return adb("shell", cmd)


def prepare():
    sh(f"mkdir -p {DIR}")
    for name in FILES:
        local = os.path.join(ROOT, "test-pdfs", name)
        if sh(f"stat -c %s {DIR}/{name} 2>/dev/null").strip() != str(os.path.getsize(local)):
            adb("push", local, f"{DIR}/{name}")
        sh(f"content call --uri content://media --method scan_file --arg {DIR}/{name}")
    rows = sh("content query --uri content://media/external/file --projection _id:_data "
              "--where \"_data like '%/pdf-speedtest/%.pdf'\"")
    for m in re.finditer(r"_id=(\d+), _data=\S+/(\S+\.pdf)", rows):
        ids[m[2]] = m[1]
    # What Android does by itself in the background a while after installing.
    print("compile:", sh(f"cmd package compile -f -m speed-profile {PKG}").strip())


def cold_open(name, first_time=True, timeout=15, extra=""):
    """Milliseconds from process start per stage, or None if the page never appeared."""
    # The wake key keeps the screen from timing out during a long run.
    sh(f"input keyevent WAKEUP; am force-stop {PKG}; logcat -c; am start --grant-read-uri-permission -n {PKG}/.MainActivity "
       f"-a android.intent.action.VIEW -t application/pdf -d content://media/external/file/{ids[name]} --ez bench_no_cache {str(first_time).lower()} {extra}")
    end = time.time() + timeout
    while time.time() < end:
        log = sh("logcat -d -s PdfSpeed:* AndroidRuntime:E")
        if m := re.search(r"viewer_ready start=(\S+) ms=(\d+)", log):
            assert m[1] == "cold", f"not a cold start: {m[0]}"
            return {**{k: int(v) for k, v in re.findall(r"stage (\S+) ms=(\d+)", log)}, "viewer_ready": int(m[2])}
        if "open_failed" in log or "FATAL" in log:
            why = re.search(r"(Caused by: .*|\S+Exception: .*)", log)
            print(f"  ! {name}: {why[1].strip() if why else 'failed'}", flush=True)
            return None
        time.sleep(0.15)
    return None


def settle(timeout=25):
    """Waits until every visible page is drawn after the last move. Returns (page, ms) of the last wait."""
    end, last = time.time() + timeout, None
    while time.time() < end:
        found = re.findall(r"stage (moving)|settled page=(\d+) ms=(\d+)", sh("logcat -d -s PdfSpeed:*"))
        # Done only if nothing moved since the last finished page, twice in a row.
        if found and found == last and not found[-1][0]:
            return int(found[-1][1]) + 1, int(found[-1][2])
        last = found
        time.sleep(0.4)
    return None, timeout * 1000


def jumps(name, stock):
    """Drags the fast scroller to far-away pages, then goes back; measures how long pages stay unfinished."""
    if cold_open(name, extra=f"--ez bench_log true --ez bench_stock {str(stock).lower()}") is None:
        return "did not open"
    time.sleep(1)
    out, before, pages = [], 1, {"scan.pdf": 60, "long.pdf": 2000}[name]
    for label, to in (("jump", 1300), ("jump", 1900), ("jump", 800), ("back", 1300)):
        for miss in (0, 40, -40, 80, -80):  # the handle is small: retry until the page really changes
            # A small scroll makes the handle appear; then drag it from where this page puts it.
            y = 395 + round((before - 1) / (pages - 1) * 1776) + miss
            sh(f"input swipe 540 1200 540 1150 60; sleep 0.25; logcat -c; input swipe 1050 {y} 1050 {to} 700")
            page, ms = settle()
            if page is None or abs(page - before) > 2:
                break
            before = page
        else:
            ms = None
        out.append(f"{label}->p{page} {'missed' if ms is None else f'{ms}ms'}")
        before = page or before
    return "  ".join(out)


def scroll(name):
    if cold_open(name) is None:
        return "did not open"
    sh(f"dumpsys gfxinfo {PKG} reset")
    # Both ways, since the file may open anywhere, even on its last page.
    sh("for i in 1 2 3 4 5; do input swipe 540 700 540 1900 120; sleep 0.25; done; "
       "for i in 1 2 3 4 5; do input swipe 540 1700 540 500 120; sleep 0.25; done")
    info = sh(f"dumpsys gfxinfo {PKG}")
    pick = lambda p: (re.search(p, info) or [None, "?"])[1]
    return (f"frames={pick(r'Total frames rendered: (.+)')} janky={pick(r'Janky frames: (.+)')} "
            f"p50={pick(r'50th percentile: (.+)')} p95={pick(r'95th percentile: (.+)')}")


def usage():
    """Total CPU ms and MB of memory of the app and its background service."""
    out = sh(f"for p in $(ps -A -o PID,NAME | grep {PKG} | awk '{{print $1}}'); do "
             "awk '{print \"cpu\", ($14+$15)*10}' /proc/$p/stat; dumpsys meminfo $p | grep 'TOTAL PSS'; done")
    return (sum(map(int, re.findall(r"cpu (\d+)", out))),
            sum(map(int, re.findall(r"TOTAL PSS:\s+(\d+)", out))) // 1024)


def cost(name):
    if cold_open(name) is None:
        return "did not open"
    time.sleep(6)
    cpu, mb = usage()
    sh(f"dumpsys gfxinfo {PKG} reset")
    time.sleep(3)
    frames = re.search(r"Total frames rendered: (\d+)", sh(f"dumpsys gfxinfo {PKG}"))
    idle_cpu, _ = usage()
    sh("input keyevent HOME")
    time.sleep(3)
    return (f"cpu={cpu}ms  idle: frames={frames and frames[1]} cpu={idle_cpu - cpu}ms  "
            f"memory={mb}MB  in background={usage()[1]}MB")


if __name__ == "__main__":
    prepare()
    if "cost" in sys.argv:
        for name in FILES:
            print(f"  {name:11} {cost(name)}", flush=True)
        sh(f"am force-stop {PKG}")
        sys.exit()
    if "jumps" in sys.argv:
        for stock in ((False,) if "new" in sys.argv else (True, False)):
            for name in ("scan.pdf", "long.pdf"):
                print(f"  {'library only' if stock else 'our scheduler':14} {name:9} {jumps(name, stock)}", flush=True)
        sys.exit()
    print("Cold start, ms: median page visible (min-max), median full viewer ready | median per stage")
    for label, first_time in (("first open", True), ("reopened", False)):
        for name in FILES:
            ok = [t for t in (cold_open(name, first_time) for _ in range(RUNS)) if t]
            if ok:
                page = [min(v for k, v in t.items() if k.startswith("preview") or k == "viewer_ready") for t in ok]
                stages = " ".join(f"{k}={statistics.median(t[k] for t in ok if k in t):.0f}" for k in ok[-1] if k != "viewer_ready")
                line = (f"{statistics.median(page):5.0f} ({min(page)}-{max(page)}), "
                        f"{statistics.median(t['viewer_ready'] for t in ok):5.0f} | {stages}")
            else:
                line = "no result"
            print(f"  {label:10} {name:11} {line}  [{len(ok)}/{RUNS} ok]", flush=True)
    print("Scrolling")
    for name in FILES:
        print(f"  {name:11} {scroll(name)}", flush=True)
    sh(f"am force-stop {PKG}")
