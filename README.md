# Collaborative text editor

[![CI](https://github.com/Satyam288-afk/Collab-doc/actions/workflows/ci.yml/badge.svg)](https://github.com/Satyam288-afk/Collab-doc/actions/workflows/ci.yml)

A real-time collaborative text editor built on a custom RGA CRDT. Work in progress.

| Milestone | State |
|---|---|
| M0 Build and CI | Done; the badge shows the latest CI run |
| M1 CRDT core | Done, unit tested |
| M2 Property tests | Done: six properties, 10,000 random histories each per build |
| M3 Snapshots and shared vectors | Done. The vectors are in [conformance](conformance/README.md) |
| M4 PostgreSQL operation log | Done |
| M5 WebSocket server, one instance | Done |
| M6 Browser editor | Done |
| M7 Several server instances, Redis | Done |
| M8 Snapshots, log compaction, opening offline | Done; storage measured in [ARCHITECTURE.md](docs/ARCHITECTURE.md#65-is-70-reduction-realistic) |
| M9 Presence and load tests | Done; latency report in [ARCHITECTURE.md](docs/ARCHITECTURE.md#measured-in-m9) |

The design, proofs, roadmap and open decisions are in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Run

Needs JDK 17 or newer, Node 22 and Docker.

```bash
docker compose up -d --wait
```

```bash
./mvnw -DskipTests package
```

```bash
COLLAB_TOKEN_SECRET="$(openssl rand -hex 32)" java -jar server/target/server-0.1.0-SNAPSHOT.jar
```

That is the server, on port 8080. A new secret invalidates every existing link. In a second terminal:

```bash
npm --prefix client ci
```

```bash
npm --prefix client run dev
```

Open <http://localhost:5173>, create a document, and open its share link in another browser. Stop the
server while you type to see offline editing.

To try two instances, start a second server with `--server.port=8081` and `COLLAB_REDIS_URL=redis://localhost:63799` (set it for the first one too), and a second editor with
`COLLAB_SERVER=http://localhost:8081 npx --prefix client vite --port 5174`. Redis is optional: without it,
instances still see each other's edits within a second, by polling the database.

Other clients can follow [docs/PROTOCOL.md](docs/PROTOCOL.md).

## Build and test

Needs JDK 17 or newer, and Docker running for the `server` tests, which start a real PostgreSQL. The
Maven Wrapper downloads Maven itself.

```bash
./mvnw verify
```

Without Docker, test only the CRDT:

```bash
./mvnw -pl crdt-core verify
```

The client's unit tests need neither Java nor Docker:

```bash
npm --prefix client test
```

Its browser tests need Chrome, the database and the packaged server from above, and a built client:

```bash
npm --prefix client run build
```

```bash
npm --prefix client run e2e
```

To replay a failing property, copy the seed from its output into `@Property(seed = "...")`.

To measure latency, start the server as above and run the load harness (about a minute per level):

```bash
npm --prefix client run load -- --editors 50,100,200
```

`--delay 40` adds 40 ms in each direction. The method and results are in section 8.4 of
[ARCHITECTURE.md](docs/ARCHITECTURE.md).

To repeat the storage measurement, which takes a few minutes:

```bash
./mvnw -pl server -am verify -DexcludedGroups= -Dgroups=measurement -Dtest=StorageMeasurementTest -Dsurefire.failIfNoSpecifiedTests=false
```

The build fails if line or branch coverage of `crdt-core` drops below 90%. The report is written to
`crdt-core/target/site/jacoco/index.html`. The client has the same limit for `src/crdt` and `src/sync`.
