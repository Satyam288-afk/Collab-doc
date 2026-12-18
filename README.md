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
| M6 onwards | Not started |

The design, proofs, roadmap and open decisions are in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Run the server

```bash
docker compose up -d --wait
```

```bash
./mvnw -DskipTests package
```

```bash
COLLAB_TOKEN_SECRET="$(openssl rand -hex 32)" java -jar server/target/server-0.1.0-SNAPSHOT.jar
```

It listens on port 8080. There is no user interface yet; [docs/PROTOCOL.md](docs/PROTOCOL.md) describes
how to create a document and connect. A new secret invalidates every existing token.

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

To replay a failing property, copy the seed from its output into `@Property(seed = "...")`.

The build fails if line or branch coverage of `crdt-core` drops below 90%. The report is written to
`crdt-core/target/site/jacoco/index.html`.
