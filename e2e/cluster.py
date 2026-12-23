#!/usr/bin/env python3
"""Runs the packaged jar as separate processes against a real PostgreSQL server.

    cluster.py kill   kills nodes with SIGKILL while a flood is computed, then compares fingerprints
    cluster.py scale  measures speed with different numbers of workers

Needs java, node/target/freshet.jar and PostgreSQL's server programs (initdb, pg_ctl). Standard library only.
"""

import argparse
import contextlib
import json
import os
import random
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAR = ROOT / "node" / "target" / "freshet.jar"


def free_ports(count):
    sockets = [socket.create_server(("127.0.0.1", 0)) for _ in range(count)]
    ports = [s.getsockname()[1] for s in sockets]
    for s in sockets:
        s.close()
    return ports


def find_postgres(given):
    found = shutil.which("pg_ctl")
    candidates = [Path(given)] if given else [Path(found).parent] if found else sorted(Path("/usr/lib/postgresql").glob("*/bin"), reverse=True)
    for c in candidates:
        if (c / "pg_ctl").exists() and (c / "initdb").exists():
            return c
    sys.exit("cannot find initdb and pg_ctl; pass --postgres-bin")


@contextlib.contextmanager
def postgres(binaries, directory):
    port = free_ports(1)[0]
    data = directory / "pg"
    log = directory / "postgres.log"
    subprocess.run([binaries / "initdb", "-D", data, "-U", "freshet", "-A", "trust", "-E", "UTF8"], check=True, stdout=subprocess.DEVNULL)
    options = f"-p {port} -c listen_addresses=127.0.0.1 -c unix_socket_directories={directory} -c max_connections=200"
    subprocess.run([binaries / "pg_ctl", "-D", data, "-o", options, "-l", log, "-w", "start"], check=True, stdout=subprocess.DEVNULL)
    try:
        yield f"jdbc:postgresql://127.0.0.1:{port}/postgres"
    finally:
        subprocess.run([binaries / "pg_ctl", "-D", data, "-m", "immediate", "-w", "stop"], check=False, stdout=subprocess.DEVNULL)


class Cluster:
    def __init__(self, directory, db, workers, coordinators=3):
        self.directory = directory
        self.db = db
        self.processes = {}
        self.killed = set()
        self.ports = {}
        names = [f"coordinator-{i}" for i in range(coordinators)]
        for name in names + [f"worker-{i}" for i in range(workers)]:
            self.ports[name] = free_ports(2)
        self.members = ",".join(f"{n}=127.0.0.1:{self.ports[n][0]}:{self.ports[n][1]}" for n in names)
        for name in self.ports:
            self.start(name)

    def start(self, name):
        listen, http = self.ports[name]
        env = dict(os.environ, FRESHET_ID=name, FRESHET_COORDINATORS=self.members, FRESHET_LISTEN_PORT=str(listen),
                   FRESHET_HTTP_PORT=str(http), FRESHET_ADVERTISE=f"127.0.0.1:{listen}", FRESHET_DB_URL=self.db,
                   FRESHET_DATA_DIR=str(self.directory / "raft"))
        with open(self.directory / f"{name}.log", "ab") as log:
            self.processes[name] = subprocess.Popen(["java", "-Xmx1g", "-jar", JAR, name.split("-")[0]], env=env, stdout=log, stderr=log)

    def kill(self, name):
        self.processes[name].send_signal(signal.SIGKILL)
        self.processes[name].wait()
        self.killed.add(name)

    def restart_killed(self):
        """Starts again what kill() ended. Anything else that is down ended by itself, which is a failure."""
        for name, process in self.processes.items():
            if process.poll() is not None and name not in self.killed:
                sys.exit(f"{name} ENDED BY ITSELF with code {process.returncode}; see {self.directory / (name + '.log')}")
        for name in self.killed:
            self.start(name)
        restarted = sorted(self.killed)
        self.killed.clear()
        return restarted

    def alive(self, kind):
        return [n for n, p in self.processes.items() if n.startswith(kind) and p.poll() is None]

    def call(self, path, body=None, patience=60):
        """Asks any living coordinator, again and again while there is no leader."""
        deadline = time.monotonic() + patience
        data = None if body is None else json.dumps(body).encode()
        problem = None
        while time.monotonic() < deadline:
            for name in self.alive("coordinator"):
                request = urllib.request.Request(f"http://127.0.0.1:{self.ports[name][1]}{path}", data=data,
                                                 headers={"Content-Type": "application/json"})
                try:
                    with urllib.request.urlopen(request, timeout=10) as answer:
                        return json.load(answer)
                except urllib.error.HTTPError as e:
                    problem = f"{e.code} {e.read().decode(errors='replace')}"
                    if e.code != 503:
                        raise RuntimeError(problem) from e
                except OSError as e:
                    problem = str(e)
            time.sleep(0.2)
        raise TimeoutError(f"no answer to {path}: {problem}")

    def metric(self, node, name, patience=60):
        """Reads one number. A node that was just started gets time to open its port."""
        deadline = time.monotonic() + patience
        while True:
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{self.ports[node][1]}/metrics", timeout=10) as answer:
                    text = answer.read().decode()
                break
            except OSError:
                if time.monotonic() > deadline or self.processes[node].poll() is not None:
                    raise
                time.sleep(0.2)
        for line in text.splitlines():
            if line.startswith(name + " "):
                return float(line.split()[1])
        return 0.0

    def cpu_seconds(self, kind):
        """Processor time used so far. Linux only."""
        ticks = 0
        for name in self.alive(kind):
            fields = Path(f"/proc/{self.processes[name].pid}/stat").read_text().rsplit(")", 1)[1].split()
            ticks += int(fields[11]) + int(fields[12])
        return ticks / os.sysconf("SC_CLK_TCK")

    def wait_for_workers(self, count):
        while len(self.call("/api/cluster")["workers"]) < count:
            time.sleep(0.2)

    def stop(self):
        for p in self.processes.values():
            if p.poll() is None:
                p.kill()
        for p in self.processes.values():
            p.wait()


def reference(scenario, directory):
    file = directory / "scenario.json"
    file.write_text(json.dumps(scenario))
    return subprocess.run(["java", "-Xmx2g", "-jar", JAR, "reference", file], check=True, capture_output=True, text=True).stdout.strip()


def kill(args, directory, db):
    scenario = {"id": "kill", "seed": args.seed, "reaches": args.reaches, "gaugeEvery": 50, "steps": args.steps,
                "partitions": 16, "checkpointEvery": 50}
    rng = random.Random(args.seed)
    cluster = Cluster(directory, db, args.workers)
    kills = 0
    before = 0.0
    try:
        cluster.wait_for_workers(args.workers)
        cluster.call("/api/runs", scenario)
        start = time.monotonic()
        while True:
            time.sleep(rng.uniform(*args.pause))
            run = cluster.call("/api/runs/kill")
            print(f"{time.monotonic() - start:6.1f} s  {run['progress']:6.1%}  {run['state']}", flush=True)
            if run["progress"] < before:
                sys.exit("PROGRESS WAS LOST: a saved checkpoint is gone")
            before = run["progress"]
            if run["state"] != "RUNNING":
                break
            down = cluster.restart_killed()
            if run["progress"] > 0.9:
                continue
            # One coordinator at most, so that two of three stay up; any number of workers but one.
            workers = cluster.alive("worker")
            victims = rng.sample(workers, rng.randint(0, len(workers) - 1))
            if not any(n.startswith("coordinator") for n in down) and rng.random() < 0.6:
                victims.append(cluster.call("/api/cluster")["leader"])
            for name in victims:
                cluster.kill(name)
                kills += 1
            print(f"          kill -9 {' '.join(victims) or 'nobody'}", flush=True)
        cluster.restart_killed()
        handed_out = sum(part["epoch"] - 1 for part in run["parts"])
        resumed = sum(cluster.metric(n, "freshet_partitions_resumed_total") for n in cluster.alive("worker"))
        cluster.stop()
        expected = reference(scenario, directory)
        print(f"{kills} processes killed\ncluster   {run['fingerprint']}\nreference {expected}")
        if run["state"] != "COMPLETE" or run["fingerprint"] != expected:
            sys.exit("WRONG ANSWER")
        print(f"{handed_out} times a partition changed hands; surviving workers resumed {resumed:.0f} from checkpoints")
        if handed_out == 0 or resumed == 0:
            sys.exit("nothing was ever recovered, so this proves nothing")
        if kills < args.at_least:
            sys.exit(f"only {kills} kills, too few to mean anything; make the run longer")
        print("identical")
    finally:
        cluster.stop()


def scale(args, directory, db):
    scenario = {"seed": args.seed, "reaches": args.reaches, "gaugeEvery": 1000, "steps": args.steps, "partitions": 64,
                "checkpointEvery": args.checkpoint_every}
    work = args.reaches * args.steps
    print(f"{args.reaches} reaches, {args.steps} steps, checkpoints every {args.checkpoint_every}; "
          f"load average {os.getloadavg()[0]:.1f} on {os.cpu_count()} processors")
    rows = []
    answers = set()
    for workers in args.counts:
        place = directory / f"scale-{workers}"
        place.mkdir()
        cluster = Cluster(place, db, workers)
        try:
            cluster.wait_for_workers(workers)
            # The first run warms the JVMs up and is not counted.
            for attempt in range(args.repeats + 1):
                name = f"w{workers}-{attempt}"
                cpu = cluster.cpu_seconds("worker")
                start = time.monotonic()
                cluster.call("/api/runs", dict(scenario, id=name))
                while (run := cluster.call(f"/api/runs/{name}"))["state"] == "RUNNING":
                    time.sleep(0.05)
                took = time.monotonic() - start
                cpu = cluster.cpu_seconds("worker") - cpu
                answers.add(run["fingerprint"])
                if run["state"] != "COMPLETE" or len(answers) > 1:
                    sys.exit(f"WRONG ANSWER with {workers} workers")
                if attempt > 0:
                    rows.append({"workers": workers, "seconds": round(took, 2), "workerCpuSeconds": round(cpu, 2)})
                    print(f"{workers:3} workers: {took:6.2f} s, {work / took / 1e6:6.1f} million reach-steps per second, "
                          f"{cpu:6.1f} s of processor time", flush=True)
        finally:
            cluster.stop()
    if args.json:
        Path(args.json).write_text(json.dumps(dict(scenario, runs=rows), indent=1) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--postgres-bin", help="directory with initdb and pg_ctl")
    parser.add_argument("--seed", type=int, default=7)
    parser.add_argument("--reaches", type=int, default=10_000)
    parser.add_argument("--keep", action="store_true", help="keep logs and data")
    commands = parser.add_subparsers(dest="command", required=True)
    k = commands.add_parser("kill")
    k.add_argument("--workers", type=int, default=5)
    k.add_argument("--steps", type=int, default=10_000)
    k.add_argument("--at-least", type=int, default=5, help="fail unless this many processes were killed")
    k.add_argument("--pause", type=float, nargs=2, default=(3.0, 7.0), metavar=("MIN", "MAX"), help="seconds between rounds of kills")
    s = commands.add_parser("scale")
    s.add_argument("--steps", type=int, default=4_000)
    s.add_argument("--checkpoint-every", type=int, default=400)
    s.add_argument("--counts", type=int, nargs="+", default=[1, 2, 4, 8])
    s.add_argument("--repeats", type=int, default=3)
    s.add_argument("--json", help="also write the timings to this file")
    args = parser.parse_args()
    signal.signal(signal.SIGTERM, lambda *_: sys.exit("terminated"))  # so that everything started here is stopped
    if not JAR.exists():
        sys.exit("build first: ./mvnw package")
    binaries = find_postgres(args.postgres_bin)
    directory = Path(tempfile.mkdtemp(prefix="freshet-"))
    done = False
    try:
        with postgres(binaries, directory) as db:
            {"kill": kill, "scale": scale}[args.command](args, directory, db)
        done = True
    finally:
        if done and not args.keep:
            shutil.rmtree(directory)
        else:
            print(f"logs are in {directory}", file=sys.stderr)


if __name__ == "__main__":
    main()
