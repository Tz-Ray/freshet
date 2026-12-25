# Running freshet

Freshet has no login and encrypts nothing between its nodes. Every setup here keeps it on a private network, and the two
local ones listen on 127.0.0.1 only.

All of them use one image. Build it in the root of the repository:

```sh
docker build -t freshet:dev .
```

The build does not run the tests. CI does, and so does `./mvnw verify`.

## On one machine, with Docker Compose

Three coordinators, four workers, PostgreSQL, Prometheus and Grafana. Needs about 8 GB of memory.

```sh
cp deploy/.env.example deploy/.env
docker compose -f deploy/compose.yaml up --detach --wait
```

| | |
|---|---|
| Browser interface and API | http://localhost:8080, and 8081 and 8082 for the other coordinators |
| Grafana | http://localhost:3000, user `admin`, password from `.env` |
| Prometheus | http://localhost:9090 |

`docker compose -f deploy/compose.yaml down --volumes` removes everything, results included.

## The proof

```sh
deploy/chaos.sh
```

It computes a scenario on one thread and notes the fingerprint. Then it starts eight runs of the same scenario on the
cluster and kills, without warning, a worker, the leader, and two workers at once, bringing each back a little later. It
passes only if

- there was work going on before and after every kill, and every unfinished partition of the dead got a new owner,
- partitions really continued from checkpoints,
- the fingerprints of all runs are the same as the first to the last bit,
- and no node fell that was not killed.

Expect five to ten minutes, about half of it the single thread. `STEPS` and `REACHES` change the size of a run, `RUNS`
their number, and `AWAY` how long a node stays dead. On a fast machine the runs may be half done before the next kill. Then
it starts more of them, so that there is something to hit. Needs `docker`, `curl`, `jq` and bash 4.4 or newer.

## On Kubernetes, with kind

```sh
deploy/k8s/kind-up.sh    # creates a cluster called freshet, deploys to it
deploy/k8s/chaos.sh      # the same proof, by deleting pods
kind delete cluster --name freshet
```

`k8s/base` is meant for any cluster. An overlay adds the database and its password; `k8s/overlays/kind` shows how. It runs
PostgreSQL in the cluster and takes the password from a file that `kind-up.sh` generates and git ignores.

Two things to know. Network policies do nothing unless the cluster's network plugin enforces them. And do not delete a
coordinator's pod with `--force`: Kubernetes might then start a second process on the same Raft log.

**A new version** can write something to the Raft log that the one before cannot read. The version that gives clusters an id
does. Applying a new image replaces the coordinators one after the other, and if a new one becomes leader while others are
old, the old ones end at every start and the new one is hardly ever ready. Kubernetes waits for that before it goes on, so the
change can hang. Stop all three first. Their volumes stay, and applying starts three again:

```sh
kubectl --namespace freshet scale statefulset/coordinator --replicas=0
kubectl --namespace freshet wait --for=delete pod --selector app.kubernetes.io/name=coordinator --timeout=60s
kubectl apply -k path/to/your/overlay    # with the new image
```

The same helps when the change already hangs. [Changing versions](../docs/architecture.md#changing-versions) says
what happens to runs and workers.

## On AWS

See [terraform/README.md](terraform/README.md). It has been validated, never applied.

## CI

`.github/workflows/ci.yml`:

| Job | Checks |
|---|---|
| `java` | Build, tests, and `e2e/cluster.py kill` against real processes |
| `ui` | Build, tests, and a walk through the page in a headless browser |
| `python` | The workbook in `civil/`, recalculated by LibreOffice, and the model in `forecast/` |
| `proof` | The Lean proof, from scratch |
| `lint` | Shell scripts, workflows, Dockerfile, compose file, Prometheus configuration, Kubernetes manifests |
| `terraform` | Format, validity, and a plan against imitated providers |
| `secrets` | gitleaks over the whole history |
| `image`, then `compose` and `kind` | Builds the image once and runs both proofs with it |

Started by hand: `long-simulation.yml` runs 20,000 new seeds of the randomized cluster tests, and `scaling.yml` measures speed
with one to four workers.
