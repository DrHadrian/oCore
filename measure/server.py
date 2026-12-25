#!/usr/bin/env python3
"""Boots real servers and saves raw data. Usage: server.py <rounds> <out dir>

Every boot: start time (the server's own "Done"), plugin times from millisecond log stamps, then,
ten seconds after the start, the JVM's own numbers (class loaders with their classes and metaspace,
threads, live heap after a full GC), then a clean stop. The world and the plugins' files exist
already (one uncounted boot first), and boots with and without plugins take turns, so both see the
same machine.
"""
import json, os, pathlib, re, shutil, subprocess, sys, threading, time, urllib.request

ROUNDS = int(sys.argv[1])
OUT = pathlib.Path(sys.argv[2]).resolve()
HERE = pathlib.Path(__file__).resolve().parent
JARS = sorted((HERE / "jars").glob("*.jar"))
MC = "26.3"
AGENT = {"User-Agent": "oCore-measure/1.0 (https://github.com/DrHadrian/oCore)"}
OUT.mkdir(parents=True, exist_ok=True)


def fetch(project):
    url = f"https://fill.papermc.io/v3/projects/{project}/versions/{MC}/builds"
    builds = json.load(urllib.request.urlopen(urllib.request.Request(url, headers=AGENT), timeout=60))
    build = max(builds, key=lambda b: b["id"])
    download = build["downloads"]["server:default"]
    target = HERE / "run" / project / "server.jar"
    target.parent.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(urllib.request.Request(download["url"], headers=AGENT), timeout=300) as r:
        target.write_bytes(r.read())
    print(project, "build", build["id"], build["channel"], flush=True)
    return build["id"]


def jcmd(pid, *args):
    r = subprocess.run(["jcmd", str(pid), *args], capture_output=True, text=True, timeout=180)
    return r.stdout + r.stderr


def set_plugins(folder, names):
    plugins = folder / "plugins"
    plugins.mkdir(exist_ok=True)
    for jar in plugins.glob("*.jar"):
        jar.unlink()
    for jar in JARS:
        if names:
            shutil.copy(jar, plugins / jar.name)


def boot(project, label, with_plugins, record=True, mysql=False):
    folder = HERE / "run" / project
    set_plugins(folder, with_plugins)
    (folder / "eula.txt").write_text("eula=true\n")
    if not (folder / "server.properties").exists():
        (folder / "server.properties").write_text(
            "online-mode=false\nlevel-type=minecraft\\:flat\nview-distance=4\nsimulation-distance=4\nserver-port=25599\n")
    started = time.time()
    process = subprocess.Popen(
        ["java", "-Xms2G", "-Xmx2G", f"-Dlog4j.configurationFile={HERE / 'log4j-ms.xml'}", "-jar", "server.jar", "--nogui"],
        cwd=folder, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
    lines, done = [], threading.Event()

    def read():
        for line in process.stdout:
            lines.append(line)
            if "Done (" in line:
                done.set()
        done.set()

    reader = threading.Thread(target=read, daemon=True)
    reader.start()
    ok = done.wait(300) and process.poll() is None
    data = {}
    if ok and record:
        time.sleep(10)
        pid = process.pid
        data["threads"] = jcmd(pid, "Thread.print")
        data["metaspace"] = jcmd(pid, "VM.metaspace", "show-loaders", "show-classes", "scale=1")
        data["loaders"] = jcmd(pid, "VM.classloader_stats")
        histogram = jcmd(pid, "GC.class_histogram")  # does a full GC first: only live objects
        data["histogram"] = "\n".join(histogram.splitlines()[:40] + [l for l in histogram.splitlines() if "drhadrian" in l or l.startswith("Total")])
        if mysql:
            for name in ("processlist",):
                data[name] = subprocess.run(
                    ["docker", "exec", os.environ["DB_CONTAINER"], "mariadb", "-uroot", "-ptest", "-e",
                     "SELECT ID, USER, DB, COMMAND, TIME FROM information_schema.PROCESSLIST"], capture_output=True, text=True).stdout
    stop_at = time.time()
    try:
        process.stdin.write("stop\n")
        process.stdin.flush()
        process.wait(90)
    except Exception as e:  # keep the log in any case
        print("stopping failed:", e)
        process.kill()
    reader.join(10)
    log = "".join(lines)
    stem = OUT / label
    stem.with_suffix(".log").write_text(log)
    for name, text in data.items():
        (OUT / f"{label}.{name}.txt").write_text(text)
    match = re.search(r"Done \(([\d.]+)s\)", log)
    result = {"label": label, "ok": bool(ok), "done_s": float(match.group(1)) if match else None,
              "wall_to_stop_s": round(stop_at - started, 1), "stop_s": round(time.time() - stop_at, 2)}
    print(result, flush=True)
    if not ok:
        print(log[-4000:])
        sys.exit("the server did not start")
    return result


def use_mysql(folder):
    """Every plugin that stores data on MariaDB, as an admin would set it."""
    for config in (folder / "plugins").glob("*/config.yml"):
        text = config.read_text()
        if not re.search(r"(?m)^storage:", text):
            continue
        text = re.sub(r"(?m)^(  type: *)sqlite", r"\1mysql", text, count=1)
        text = re.sub(r"(?m)^(    username: *)\S+", r"\1root", text, count=1)
        text = re.sub(r'(?m)^(    password: *)""', r'\1"test"', text, count=1)
        config.write_text(text)


builds = {p: fetch(p) for p in ("paper", "folia")}
results = []
for project in builds:
    boot(project, f"{project}-warmup-none", False, record=False)
    boot(project, f"{project}-warmup-all", True, record=False)
for i in range(1, ROUNDS + 1):
    for project in builds:
        results.append(boot(project, f"{project}-none-{i}", False))
        results.append(boot(project, f"{project}-all-{i}", True))
if os.environ.get("DB_CONTAINER"):
    use_mysql(HERE / "run" / "paper")
    results.append(boot("paper", "paper-all-mysql", True, mysql=True))
(OUT / "results.json").write_text(json.dumps(
    {"builds": builds, "jars": {j.name: j.stat().st_size for j in JARS}, "boots": results}, indent=1))
