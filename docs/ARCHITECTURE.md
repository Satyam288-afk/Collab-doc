# Collaborative text editor: architectural analysis

Status, 2026-12-20: M0 to M9 are implemented (`crdt-core`, `conformance`, the `server` on one or more instances with log compaction, the browser `client` with presence, and a load harness in `client/load`). Everything else is a proposal.

Claims in this document carry one of four labels where the difference matters:

- **Proven**: follows from an argument given here or in a cited paper, under stated assumptions.
- **Checked**: I ran a throwaway model and report exactly what it covered.
- **Estimate**: arithmetic from stated inputs, not a measurement.
- **Target**: a goal with no evidence yet.

## 0. Starting point

There was no existing repository when this was written. A search of this machine found only unrelated Spring tutorial projects, so this is a new design.

Toolchain on this machine (Apple M1, 8 cores, 8 GB RAM):

| Need | Found | Consequence |
|---|---|---|
| Java 17 | JDK 22 and 25 only | Compile with `--release 17`; CI runs tests on a real JDK 17 |
| Maven | Not installed | Use the Maven Wrapper, no global install needed |
| Docker | Compose v5.1.0 present, daemon not running | Start Docker Desktop before the PostgreSQL and Redis milestones |
| Load tool | None | Custom Node harness (section 8.4) |
| RAM | 8 GB | Two JVMs, PostgreSQL, Redis and the load generator will compete; results must say so |

Version findings that affect the plan:

- **Spring Boot**: open-source support for 3.5 ended 2026-06-30, and 4.0 ends 2026-12-31. Use **4.1.x** (supported to 2027-07-31). 4.2.0 is only weeks old. Both keep Java 17 as the baseline.
- **jqwik versus JUnit**: Boot 4.1 manages JUnit 6, while jqwik's engine is built on JUnit Platform 1.x. The CRDT module therefore must not inherit Boot's dependency management. It should not depend on Spring anyway, so the module boundary solves this.
- **jqwik policy**: from 1.10 the maintainers state that the project is not meant to be used by AI coding agents, and its runtime output is designed to interfere with them. Version 1.9.3 (EPL 2.0) predates this. We pin 1.9.3 (decision D1, section 11).

## 1. Architecture overview

### 1.1 The question to settle first: why a CRDT at all?

PostgreSQL will give every operation a position in one total order per document. With a central order you could use operational transformation or plain server-side rebasing, and you would not strictly need a CRDT. Expect to be asked this.

| Approach | Strength | Cost |
|---|---|---|
| OT with a central server | No tombstones, small metadata | Transform functions are easy to get wrong; a long offline branch must be transformed against everything missed |
| Server rebasing | Simple server | Clients rebase on every remote edit; server arbitrates every conflict |
| **RGA CRDT plus a server log** | Local edits never wait; offline edits merge by the same code path as live ones; any instance can accept any edit | Tombstones, per-character identity, harder client |

The CRDT is justified here by requirement 8 (offline editing) and requirement 5 (multiple instances), not by the absence of a server. The two mechanisms do different jobs:

- **The CRDT decides what the document looks like.** It needs no order beyond "an element's origin arrives first".
- **The log sequence number decides who has received what.** It turns synchronisation into one integer per client.

Do not let the second leak into the first. If document content ever depends on `server_seq`, optimistic edits stop converging.

### 1.2 Components

```
 Browser A                     Browser B                     Browser C
+-----------------+          +-----------------+          +-----------------+
| CodeMirror view |          |       ...       |          |       ...       |
| Editor binding  |          +--------+--------+          +--------+--------+
| TS RGA replica  |                   |                            |
| Sync client     |                   |                            |
| IndexedDB queue |                   |                            |
+--------+--------+                   |                            |
         | WebSocket                  | WebSocket                  | WebSocket
+--------v----------------------------v------+   +-----------------v---------+
| Instance 1                                 |   | Instance 2                |
|  WebSocket gateway  (sessions, framing)    |   |  same components          |
|  Document session   (one mailbox per doc)  |   |                           |
|  Java RGA replica   (validation, snapshot) |   |                           |
|  Persistence        (transaction boundary) |   |                           |
|  Fan-out bus        (Redis adapter)        |   |                           |
+------+----------------------+--------------+   +-----+--------------+------+
       |                      |                        |              |
       |                 +----v------------------------v----+         |
       |                 | Redis Pub/Sub: a hint, can be    |         |
       |                 | lost without losing data         |         |
       |                 +----------------------------------+         |
+------v--------------------------------------------------------------v------+
| PostgreSQL: the source of truth                                            |
| documents | operations | replica_progress | snapshots                       |
+----------------------------------------------------------------------------+
```

Any instance can serve any document. Routing by document ID at the load balancer would reduce duplicate in-memory replicas, but correctness must not depend on it.

### 1.3 Modules

| Module | Contents | May depend on |
|---|---|---|
| `crdt-core` | RGA, IDs, operations, causal buffer, snapshot codec | JDK only |
| `server` | WebSocket, sessions, persistence, Redis, compaction | `crdt-core`, Spring |
| `client/src/crdt` | TypeScript RGA | Nothing |
| `client/src/sync` | Socket, queue, IndexedDB | `client/src/crdt` |
| `client/src/ui` | React, CodeMirror, later presence | `client/src/sync` |
| `conformance` | Shared test vectors in JSON | Nothing |
| `loadtest` | Node harness reusing `client/src/sync` | `client/*` |

## 2. Data flow: two users insert at the same position

The document is `Hi`. Alice and Bob both place the cursor after `i` and type at the same moment, Alice `!` and Bob `?`.

Identifiers are written `counter@replica`. Existing elements are `H = 1@s` and `i = 2@s`. Both replicas have seen counter 2, so both allocate counter 3.

```
Alice                       Instance 1 / PostgreSQL / Instance 2              Bob
insert 3@alice '!' after 2@s                          insert 3@bob '?' after 2@s
screen: Hi!   (immediate)                             screen: Hi?   (immediate)
   |--- op ------------------> [1]                  [2] <------------- op ---|
                               tx: seq 41 = 3@alice
                                             tx: seq 42 = 3@bob
   <-- 41: own echo ----------                        ----- 41: 3@alice ---->
   <-- 42: 3@bob -------------                        ----- 42: own echo --->
screen: Hi?!                                          screen: Hi?!
```

The rule orders siblings by **descending ID**, and `3@bob > 3@alice` because the counters tie and `bob > alice`.

- **Alice receives `3@bob`.** Start right of `2@s`. The next element is `3@alice`, which is smaller, so insert here: `H i ? !`.
- **Bob receives `3@alice`.** Start right of `2@s`. The next element is `3@bob`, which is larger, so skip it. Insert after: `H i ? !`.

Two things to notice:

1. The sequence numbers 41 and 42 played no part in the ordering. Had Bob committed first, the text would still be `Hi?!`.
2. Alice applied her own operation before 42 and Bob applied his before 41. The replicas really did apply operations in different orders. The CRDT is what makes that safe.

### What each crash point does

| Failure | Result |
|---|---|
| Instance dies before commit | No ack. The client still holds the operation and resends it. |
| Instance dies after commit, before ack or publish | The client resends and gets a duplicate ack. Other instances find the gap in PostgreSQL (section 4.4). |
| Redis drops the message | Same recovery as above. |
| Commit outcome unknown (connection lost during commit) | The instance discards in-memory state for that document, reloads from PostgreSQL, and lets the client resend. |

## 3. CRDT design

### 3.1 Intuition

Positions such as "insert at index 5" break under concurrency because index 5 means different things to different people. RGA instead gives each character a permanent name and says "insert after the character named X". Names never shift. Two problems remain, and the rest of this section answers them: what if X was deleted, and what if two people insert after the same X?

This design is the *timestamped insertion tree* formulation by Attiya et al. [1] of the original RGA by Roh et al. [2]. It uses Lamport-style IDs instead of the original's four-part `s4vector`.

### 3.2 Data model

```
ReplicaId  = UUID, compared as canonical lowercase text
ElementId  = (counter: long, replica: ReplicaId)     total order: counter, then replica
Element    = (id: ElementId, codePoint: int, deleted: boolean)
State      = ordered list of Elements beginning with a ROOT sentinel
             + index ElementId -> Element
             + maxCounter
```

An element is one Unicode **code point**. UTF-16 units would let a concurrent insert split a surrogate pair into invalid text. Code points can still split a multi-part emoji; that affects appearance, not convergence, and is accepted.

**Trap: comparing replica IDs.** Java's `UUID.compareTo` treats the two halves as signed numbers. JavaScript compares the text. For `7fffffff-…` and `80000000-…` the JVM here returned `+1` for `UUID.compareTo` and `-1` for text comparison (checked). Using the obvious Java method would make the server and browser order concurrent inserts differently, but only for some ID pairs. Both sides must compare canonical text.

### 3.3 Operations

```
OpEnvelope { replica, clientSeq, op }

Insert { startCounter, origin: ElementId, text }     n code points, counters start..start+n-1
Delete { targets: [ (replica, startCounter, length) ] }
```

- `clientSeq` is 1, 2, 3… for each replica with no gaps. It identifies an **operation** for deduplication and resend.
- `counter` is the Lamport clock. It identifies and orders **elements**, and does have gaps from any one replica's view.

Merging these two into one number is tempting. It loses the ability to notice a missing operation, because gaps in a Lamport clock are normal.

An `Insert` of `n` characters is shorthand for `n` single inserts, each one's origin being the previous character. A 10,000-character paste becomes one log row. Deletes do not consume Lamport counters because they need no ordering.

### 3.4 Algorithms

**Generate locally.** `counter = maxCounter + 1`, where `maxCounter` covers every element ever seen, including deleted ones. The origin is the visible element left of the cursor, or ROOT.

**Integrate an insert:**

```
if id is already present:      return DUPLICATE
if origin is not present:      return MISSING_DEPENDENCY(origin)
p = position just right of origin
while p is inside the list and element[p].id > id:  p++
insert at p;  maxCounter = max(maxCounter, id.counter)
```

**Integrate a delete.** If any target is unknown, report a missing dependency. Otherwise set `deleted = true`, which is permanent, and drop the character content.

**Missing dependencies.** Keep the operation in a buffer keyed by the ID it waits for. When that element arrives, retry its waiters. The buffer has a size limit; exceeding it triggers a resync.

### 3.5 Invariants

| # | Invariant | Who enforces it |
|---|---|---|
| I1 | Element IDs are globally unique, and one ID always means the same origin and character | A fresh replica ID per page load; strictly increasing counters |
| I2 | An element's counter is greater than its origin's counter; for a local insert, greater than every counter seen | Lamport clock; server validation |
| I3 | An element is integrated only after its origin, a delete only after its targets | Causal buffer; server validation |
| I4 | `deleted` only goes from false to true | No operation clears it |
| I5 | An element, once placed, never moves relative to another | Integration only inserts |
| I6 | Every prefix of the server log is causally closed | Server accepts each replica's operations in `clientSeq` order and rejects unknown references |

### 3.6 Why replicas converge

There are two separate claims, and they need different invariants.

**Claim 1, convergence (proven, given I1, I3 and I4).** Any two delivery orders of the same operations give the same state.

Any two orders that respect I3 can be turned into each other by swapping neighbouring independent operations. So it is enough to show that each such pair commutes.

- **Two inserts `x` and `y`, with `x > y`.** Each lands just before the first smaller element to the right of its origin. `x` never stops `y`'s scan, because `x` is larger, so `y` always passes it. `y` could stop `x`'s scan only if `y` sits among the elements `x` skips. Those are all larger than `x`, but `y` always has a smaller element (or the end) immediately to its right. So `y` can only be at the very end of that stretch, which is the slot `x` was heading for anyway. Both orders give `x y` there.
- **Insert and delete.** The scan ignores the deleted flag, and a delete moves nothing.
- **Two deletes.** Setting a flag twice, or two flags in either order, gives the same result.

Duplicates are ignored because the ID already exists. ∎

**Claim 2, placement (proven, given I1 to I3).** The list equals a depth-first walk of the tree in which each element's parent is its origin, visiting siblings in descending ID order.

By induction. Insert `x` with origin `o` into a list that already matches. The scan finds the right place because:

- **It skips what it should.** A larger sibling `s` has `s > x`, and by I2 all its descendants are larger still.
- **It stops where it should.** Next comes a smaller sibling, or the first element after `o`'s subtree. That element is a smaller sibling of `o` or of one of `o`'s ancestors `a`, so it is less than `a`, and `a ≤ o < x`.

Claim 2 gives two properties users notice: text typed left to right stays together, and a new character appears exactly where it was typed.

**What the Lamport clock is really for.** It is often said that RGA needs Lamport timestamps to converge. I assumed that too, and my model contradicted it. With this integration rule, Claim 1 does not use I2. The clock is needed for Claim 2. Without it, B types `1@b` at the start, A receives it, then A types at the start and allocates `1@a`. Since `1@b > 1@a`, A's character jumps to the right of B's. Every replica agrees, and every replica is wrong.

| Run (checked with a throwaway Python model) | Cases | Result |
|---|---|---|
| Lamport, 2 replicas, 6 events, every permutation | 8,344 histories, 3,185,620 schedules | All agree, all match the tree |
| Lamport, 3 replicas, 5 events, every permutation | 2,956 histories, 181,080 schedules | All agree, all match the tree |
| Lamport, random, up to 5 replicas and 35 operations, duplicates | 20,000 histories, 60,000 schedules | All agree, all match the tree |
| **No Lamport**, 2 replicas, 6 events, every permutation | 6,066 histories | All agree; **229 do not match the tree** |
| **Arbitrary IDs**, every origin tree of up to 6 elements | 16,807 trees at size 6 | All agree |
| Local inserts that miss the cursor | 1,816 inserts each | Lamport: 0. **No Lamport: 81** |

An event is a local edit or a full sync from one replica to another.

**I2 has two parts.** Exceeding the origin's counter gives Claim 2, and the `Insert` constructor enforces it. Exceeding every counter *seen* is what puts local text at the cursor, and only the author can get that right: no other replica can tell from the operation.

**Consequence for testing:** a suite that checks only convergence cannot detect a broken clock. Section 8.2 shows this measured on the real code.

**Limits.** The proofs cover the algorithm, not the Java or TypeScript code, and the model covers small cases only. It does not count towards the 10,000-scenario target, which the real Java code must meet. Claim 1 is a safety property; making sure operations eventually *arrive* is the job of sections 4 and 5. Gomes et al. [3] give a machine-checked convergence proof of RGA in Isabelle/HOL. They state that RGA requires an ID order consistent with causality, so keep I2 regardless.

### 3.7 The tricky cases from the brief

| Case | Behaviour |
|---|---|
| Same-position inserts | Descending ID order (section 2) |
| Delete X while another user inserts after X | X becomes a tombstone and still anchors the insert; the new text survives |
| Duplicate operation | Insert: ID already present. Delete: flag already set |
| Out of order | Buffered until the origin arrives |
| Long disconnection | Same merge code; section 5 covers transport |
| Several inserts around deleted characters | Tombstones keep their place, so the proof applies unchanged |
| Server restart mid-operation | Uncommitted work is resent by the client; committed work is replayed |

### 3.8 Known weakness: interleaving

Converging is not the same as reading well. Alice types `cat` and Bob types `dog`, concurrently, at the same place (checked in the model):

- Typed left to right: `dogcat`. Each word stays whole.
- Typed right to left, moving the cursor back before each letter: `dcoagt`.

Weidner and Kleppmann [4] classify RGA the same way: forward non-interleaving is proven, backward interleaving occurs. Their Fugue algorithm avoids it by also recording a right-hand origin.

**Recommendation:** implement RGA as you asked, since normal typing is left to right. Record this limitation, and add a test that documents it. Fugue is a good later experiment because only the tree and integration rule change.

### 3.9 Data structure and cost

| Operation | Linked list + hash map | Blocks + balanced tree |
|---|---|---|
| Integrate by ID | O(1) + elements skipped | O(log n) + skipped |
| Index ↔ ID (client only) | O(n) | O(log n) |
| Memory per character | 98 bytes in Java (measured, JDK 25) | A few bytes in long runs |

Start with the first. It is easy to reason about and becomes the reference oracle for anything faster. The server never needs index lookup.

The TypeScript version is also a linked list. Cost of one operation in Node 22 on the M1 (measured, 300 random positions, text inserted in runs of 50):

| Characters | Local insert, p50 / p95 | Remote insert with its editor position, p50 / p95 |
|---|---|---|
| 10,000 | 0.02 / 0.04 ms | 0.05 / 0.11 ms |
| 100,000 | 0.26 / 0.54 ms | 0.50 / 1.00 ms |
| 1,000,000 | 4.7 / 8.5 ms | 7.1 / 12.5 ms |

A batch of remote operations needs only one walk over the list, however many it holds. Local edits need one walk per changed place, so an edit in thousands of places at once is slow in a large document. Move to blocks only if milestone M9 shows it matters. Runs are in the wire format from day one so that this change never alters the protocol.

## 4. Backend design

### 4.1 WebSocket layer

**Raw `WebSocketHandler`, not STOMP.** STOMP adds its own topics, acknowledgements and broker relay. We need per-document sequence numbers and our own acknowledgements, so its semantics would compete with ours.

The messages are specified in [PROTOCOL.md](PROTOCOL.md). JSON first, because it can be read in browser tools. A binary format is a later, measured change.

**The echo is the acknowledgement.** The first draft had a separate `ack` message. Instead, authors receive their own operations back in log order, like everyone else. There is then one stream, one cursor, and no special case for the author. It costs one extra recipient per operation.

**Authentication.** The first message carries a token signed with HMAC-SHA256 that grants one user access to one document. It is not sent in the URL, because URLs end up in logs. Tokens cannot be revoked, and their lifetime is also the longest time someone can stay offline and still synchronise.

**Validation.** One malformed operation in an append-only log can break every replica forever. These checks run **under the row lock**, after duplicates are removed:

- The replica ID belongs to this user. The first user to write with an ID owns it.
- `clientSeq` is exactly the next expected one. Anything else is answered with the last stored number.
- The origin or target exists, the new IDs are unused, and `counter ≤ maxCounter + 1`.

The last bound is exact. An honest client allocates `1 + max(seen)`, and everything it has seen is either already in the log or is its own earlier operation, which is processed first. Without the bound, one client could send a counter near 2^53, past which JavaScript integers lose precision, and poison the document for everyone.

**Why under the lock.** The first draft checked before the transaction. That is wrong when one batch holds operations of two replicas, for example after a page reload. If the first replica's operation is refused because of a gap, a second replica's operation that refers to it must be refused too. Only the transaction knows which operations were really accepted, so each one is applied to the in-memory replica as it is admitted and the next is checked against that.

**Slow clients.** Each connection has its own queue and sends on its own thread, so a blocked socket delays nobody else. The queue is bounded. On overflow, close the socket. The client reconnects with its cursor and catches up. Never drop individual messages and never let one slow reader block a document.

### 4.2 One mailbox per document

All work for a document inside an instance runs on one logical thread: a queue drained by a shared pool. The CRDT needs no locks, and ordering bugs become impossible to write by accident.

The mailbox runs the database transaction itself and blocks while it lasts. The first draft forbade that and kept the transaction on another thread. Blocking is simpler and safe here: operations that arrive meanwhile queue up and share the next transaction, so batches grow exactly when the database is the bottleneck. The cost is one pool thread per document being written, and the pool is the size of the connection pool anyway.

**Crash-only sessions.** If anything unexpected happens, such as a commit with an unknown outcome, the session does not try to repair its memory. It disconnects everyone and is discarded. Clients reconnect, the state is rebuilt from the log, and resending is safe. Recovery is then the same code path as a server restart, which the tests exercise constantly.

**Long catch-ups** are sent page by page before the client joins the mailbox. Only the last, short page is sent inside it, atomically with subscribing, so a newcomer neither misses an operation nor holds up the others.

### 4.3 PostgreSQL

```sql
documents        (id uuid PK, title text, head_seq bigint, log_floor bigint,
                  log_epoch int, created_at)
operations       (doc_id, server_seq, replica_id, client_seq, payload, created_at,
                  PRIMARY KEY (doc_id, server_seq),
                  UNIQUE (doc_id, replica_id, client_seq))
replica_progress (doc_id, replica_id, user_id, last_client_seq,
                  PRIMARY KEY (doc_id, replica_id))
snapshots        (doc_id, up_to_seq, state bytea, created_at,
                  PRIMARY KEY (doc_id, up_to_seq))
```

The draft gave snapshots a format version and a SHA-256 column. Both were dropped in M8: the bytes carry their own version and a CRC-32, and comparing states needs no stored hash.

**Transaction for a batch** (implemented in `OperationLog.append`):

```
BEGIN
  SELECT head_seq FROM documents WHERE id = ? FOR UPDATE      -- lock first
  read replica_progress; keep only operations with clientSeq = last + 1
  INSERT INTO operations ...  numbered head + 1, head + 2, ...
  UPSERT replica_progress; UPDATE documents SET head_seq
COMMIT
then: acknowledge, deliver locally, publish to Redis
```

The lock must come before the duplicate check. In the other order, two simultaneous resends both see "not stored yet". An earlier draft reserved numbers first and rolled back on a duplicate, which did extra work exactly when the lock was contended.

The result reports the last stored `clientSeq` for each replica. That one number answers both questions a client has: anything at or below it is safe to acknowledge, and anything above it must be resent from there.

**Unknown outcome.** If the connection dies during commit, nobody can tell whether it succeeded. The only safe response is to submit the same operations again, which the duplicate check makes harmless.

**Why not `BIGSERIAL`?** Sequences hand out numbers before commit. Transaction A takes 10, B takes 11, and B commits first. A reader sees 11, moves its cursor to 11, and never sees 10. That is silent, permanent loss. Holding the document's row lock until commit makes commit order equal sequence order, and leaves no gaps after a rollback.

This is not a rare theoretical case. With a plain `BIGSERIAL` table and a reader following its cursor (measured, three runs each on this machine):

| Parallel writers | Rows committed | Rows the reader never saw |
|---|---|---|
| 2 | 2,000 | 1, 3, 1 |
| 8 | 8,000 | 263, 264, 257 |

The price is one writer at a time per document. That is acceptable because batching shares the commit and different documents do not contend. It is the first place to look if write latency misses its target.

**Stalled writers.** A writer that freezes while holding the lock would block its document for everyone. `application.yaml` therefore sets `lock_timeout`, `statement_timeout`, `idle_in_transaction_session_timeout` and a socket timeout.

**Commit before broadcast.** Broadcasting first would save one commit of latency, but a failed commit would leave other users holding an operation the log lacks. Keep the durable order and optimise only with evidence.

### 4.4 Redis fan-out

Redis documents Pub/Sub as at-most-once: a message missed by a subscriber is gone [5]. So it is a latency optimisation and never a data path that must work. Implemented in M7 (`RedisFanout`); Redis is optional.

After each commit, the instance publishes `"<document> <to>\n<message>"`, where the message is exactly the `ops` text it has just sent its own clients. Pages over 128 KB are announced without their operations. Every instance, the sender included, handles a message the same way:

```
to <= seq                                → old news or a repeat: ignore
the message starts at seq + 1, ends at to → apply it and forward the text unchanged
otherwise (a gap, or no operations)       → read the log up to its head and deliver that
```

There is no need to wait for a missing message before reading the log. Publishing happens after the commit, so anything a message refers to is already stored.

A gap only shows up when a later message arrives, so the **last** lost message would go unnoticed. Each instance therefore also reads `head_seq` of all its open documents once a second, in one query, and treats any advance like a message without operations.

**One channel for all documents.** The first draft subscribed per document and had to subscribe before reading the log, or an operation could slip between the two. With one channel an instance is always subscribed, so that race cannot happen. The cost is that every instance receives every document's operations, so the incoming traffic grows with the number of instances times the total edit rate. That is fine for a few instances. Per-document channels (or Redis 7's sharded Pub/Sub) are the first change to make at scale.

**Redis unavailable.** Publishing never waits: while disconnected, commands fail immediately instead of queuing without limit, and each lasts at most 2 seconds. The server starts without Redis and keeps trying to connect in the background, and the client library reconnects and resubscribes by itself. Meanwhile, users on one instance are unaffected and users on different instances see each other's edits within the polling interval. That is a degraded mode, not an outage. Redis Streams would add durability we already have in PostgreSQL.

Measured, two instances on one machine through loopback (100 sequential edits, polling turned off), the time for an edit to reach a client on the other instance:

| Run | p50 | p95 | Max |
|---|---|---|---|
| Alone | 6.4 ms | 11.7 ms | 21.2 ms |
| While another build ran | 7.6 ms | 13.8 ms | 86.6 ms |

This shows the path works. It is not evidence for real networks, where the 100 ms target still has to be measured (M9).

### 4.5 Instance delivery order

Instances forward operations to clients in contiguous `server_seq` order. The CRDT does not need this; the **cursor** does, since one integer can only describe "everything up to N". The client also applies defensively, so a bug here causes a resync and not divergence.

### 4.6 Failure summary

| Failure | Detection | Recovery | User sees |
|---|---|---|---|
| Redis message lost | Sequence gap or poll | Read PostgreSQL | Up to 1 s delay |
| Redis down | Client library error | Polling | Cross-instance edits up to 1 s late |
| PostgreSQL down | Failed transaction | No acks; bounded queue, then close sockets | "Not saved", typing continues |
| Instance crash | Socket closes | Reconnect to any instance | Brief reconnect |
| PostgreSQL failover loses acknowledged commits | A log epoch, stored with the document and sent in `hello`, no longer matches | Resync from the server; lost operations are **not** recovered automatically | Possible loss of recent edits |

The last row is the honest limit of "PostgreSQL is the source of truth". With asynchronous replication, a failover can lose commits already acknowledged, and clients have by then removed them from their outbox. Comparing the cursor with `head_seq` is not enough to detect it, because new edits soon reuse the lost sequence numbers; hence the epoch, which an operator increments on failover. Synchronous replication prevents it at a latency cost. For this project, run one primary, detect the condition, and document it.

## 5. Offline synchronisation

### 5.1 Client state

Stored in IndexedDB: the **outbox** of unacknowledged operations (since M6), and a **copy** of the document with its cursor and epoch (since M8).

The first draft wrote each operation to the outbox *before* sending it. That adds the latency of a disk write to every keystroke and protects nothing: whichever of the two fails, the other still has the operation. The client now does both at once. What matters is the order *within* the outbox, since a missing operation blocks all later ones of its replica. IndexedDB runs writes to one store in order, so a crash can lose only the newest entries.

**The copy** lets a page open the document, and accept edits, while the server is unreachable. State, cursor and epoch are one IndexedDB record, since a cursor newer than its state would skip operations silently. It is written at most every 2 seconds, and **only while nothing is pending**. Only then is the replica exactly the server's state at the cursor. A copy with unconfirmed text in it would show that text after a reload even if the server never stored it.

That rule has a consequence that random testing found. The copy can be older than some outbox entries: an edit typed after more text arrived may refer to characters the copy lacks. Reopening the page first treated this as fatal. It is not: those characters come with the catch-up, so such entries wait in the replica until then. Only if any are still waiting at `ready` has the server lost what they refer to. Own entries are allowed to wait without limit, since a cap would drop them after a long offline session.

The application itself still has to load. Without a service worker, opening a page while the web server is down fails before any of this runs. In development and in the tests the editor is served separately from the API, so only the API is down.

### 5.2 Reconnection

```
1. connect, send hello {cursor}
2. cursor >= log_floor:  server sends operations after the cursor
   cursor <  log_floor:  server sends the snapshot, then the operations after it
3. client applies them; for a snapshot, it loads the state and reapplies its outbox
4. client resends its outbox in clientSeq order
5. server accepts new operations and re-acknowledges duplicates
6. live
```

Nothing is rebased or transformed. An operation written offline three days ago says "after `57@x`", and that still has exactly one meaning.

Replacing local state with a snapshot is safe because the client's cursor is below the snapshot's position. The snapshot therefore contains everything the client had received from the server, and the outbox holds the rest. The client keeps its replica ID and operation numbers, and shows the replacement to the editor as one change, so cursors elsewhere in the text stay where they are.

### 5.3 Replica identity is the dangerous part

If two writers share a replica ID, they create different characters with the same ID. I1 fails and replicas diverge permanently. Realistic causes are two tabs reading the same IndexedDB, and "Duplicate tab", which copies `sessionStorage`.

**Rule:** create a new replica ID on every page load and never persist it as "mine". Old outbox entries keep their original replica ID and are resent under it. If two tabs resend the same old entries, the operations are identical, so deduplication handles it. A Web Lock limits the duplicated traffic but is not needed for correctness.

The cost is many short-lived replicas. That affects `replica_progress` and the snapshot's replica table. It also exposes RGA's interleaving across replicas if a user reloads mid-word, which is cosmetic.

### 5.4 What offline merging does not give you

Convergence does not preserve meaning. If one user deletes a paragraph while another edits inside it offline, the result is the surviving fragments of the second user's typing. That is consistent and possibly nonsense. After a long offline period, the UI should show what was merged.

## 6. Snapshots and compaction

### 6.1 Two different things called "compaction"

| | Log truncation | Tombstone removal |
|---|---|---|
| Removes | Rows whose effect is in a snapshot | Deleted elements from the snapshot itself |
| Safe when | The snapshot keeps every element ID, including deleted ones | No replica can still send an operation that refers to the removed element |
| Needs to know about offline clients | **No** | **Yes, all of them** |
| This project | Implement | Do not implement; discuss |

This resolves the apparent conflict in the brief, between reducing storage and never destroying what a disconnected client needs. The client does not need the old *rows*. It needs their *information*: which elements exist, in what order, and which are deleted. A snapshot that keeps tombstones holds all of it.

Removing tombstones is fundamentally different. An offline client may be about to insert after a deleted character, and without the tombstone there is nowhere to put it. Attiya et al. [1] prove that for a broad class of list protocols, metadata must grow at least linearly with the number of deletions, so this is not a limitation of our design in particular. The alternative is an expiry policy such as "offline longer than 30 days cannot merge automatically", which is a product decision.

### 6.2 Snapshot contents

```
"RGA", format version,
replica table [uuid],
runs in document order: (replica index and deleted flag, start counter, length),
all visible text as UTF-8,
CRC-32
```

Implemented in `SnapshotCodec`. Two fields from the first draft were dropped:

- **`upToSeq`** lives beside the bytes, in the database row or network frame. The sequence number is delivery state, and section 1.1 keeps that out of the CRDT.
- **`maxCounter`** is recomputed on load. Every element is present, deleted ones included, so storing it would only add a value that could disagree. If tombstone removal is ever added, it must be stored, under a new format version.

Equal states always give equal bytes, so comparing snapshot hashes detects divergence. A replica with operations still waiting refuses to create a snapshot, because they would be lost.

Origins are not stored. The integration rule reads only IDs and their order, so the ordered list is sufficient. Consecutive characters from one replica compress into one run, and a deleted run costs a few bytes whatever its length.

Deduplication must outlive the log. Once rows are deleted, their unique index no longer protects anything, so `replica_progress` is the authority and is never truncated.

### 6.3 Procedure

Implemented in M8 (`Compactor`), every 30 seconds on each instance:

```
1. Find documents with 1,000 or more operations since their newest snapshot
2. Load the newest snapshot P and replay the log after it, up to some S
3. Encode, then verify: decode the bytes and compare with the state just built
4. INSERT the snapshot at S, ignoring a duplicate
5. BEGIN; lock the document row; log_floor = F = min(P, S - 1,000);
   delete rows <= F and snapshots older than P; COMMIT
```

The draft also triggered on 256 KB and took an advisory lock so that only one instance compacts. Both were left out. Size is roughly proportional to operations at typing speed, and two instances compacting at once build the same snapshot: storing ignores the duplicate, and truncating twice is harmless. The cost is repeated work, which is the first thing to revisit with many instances.

Because only rows that `P` covers are deleted, the retained tail has no effect unless it exceeds the snapshot interval. The measurements below confirm this.

- **Boundary consistency.** Sequence numbers are contiguous and commit in order, so rows up to `S` are final the moment `S` is visible. Editing does not pause.
- **Rebuild from the log, not live memory.** This exercises the recovery path continuously, so a replay bug shows up as a failed verification, not during an outage.
- **Keep the last two snapshots** (`P` and `S`) and only delete rows covered by the older one. A corrupt latest snapshot can then still be rebuilt.
- **Keep a recent tail** so that short disconnections receive a few operations and not a whole document.
- **Race.** A client may be reading the log while rows are deleted. Every read checks that its first row is `cursor + 1`, and if not, whether the floor has passed the cursor. The catch-up then starts over from the newest snapshot, and loading a document retries.
- **Clients behind the floor** receive the newest snapshot that decodes, then the operations after it (protocol: the `snapshot` message).

**Recovery:** load the newest snapshot that decodes, replay the rows after it, and check that they are contiguous up to `head_seq`. A damaged newest snapshot is skipped in favour of the older one, which still covers every deleted row.

### 6.4 "Append-only" and "compaction" are in tension

Requirement 6 asks for an append-only log and requirement 7 for less storage. Strictly, you cannot have both. The precise statement is: rows are never updated, and only a whole prefix is ever removed, after a verified snapshot covers it. The cost is losing character-level history before the floor. If version history matters, archive old rows and do not delete them.

### 6.5 Is 70% reduction realistic?

Before M8, an estimate. One single-character operation costs about 246 bytes (measured in PostgreSQL 18 with 100,000 synthetic rows from 20 interleaved replicas, 9-byte payloads):

| Part | Bytes per operation |
|---|---|
| Row | 101 |
| Primary key index | 41 |
| Unique index on (document, replica, clientSeq) | 103 |
| **Total** | **246** |

The unique index costs as much as the data. It is only a backstop, because `replica_progress` under the row lock already decides what is a duplicate. M8 should consider dropping it.

The same character in a snapshot run costs 1 byte plus a share of a 10 to 20 byte run header. If the log is truncated, the reduction should easily exceed 70%. If the log is kept, snapshots **add** storage and the reduction is negative.

So the number says more about retention and typing pattern than about engineering. Define it before measuring:

> reduction = 1 − (snapshots + retained log + `replica_progress`) / (full log), including indexes, on a recorded workload, at a stated retention setting.

Also note that `DELETE` does not shrink PostgreSQL files; it frees space for reuse. Measure after a vacuum and report both logical and on-disk sizes.

**Measured in M8** (`StorageMeasurementTest`, PostgreSQL 18 on this machine). The workload is 10 people typing in turns, with a new replica for every page load. 85% of actions are single keystrokes at the cursor, 10% backspaces, 4% cursor jumps and 1% deletions of 5 to 50 characters. Every keystroke is one row, as in the browser. The same workload runs twice, without and with compaction every 1,000 operations, and must produce the same document. Sizes include indexes and TOAST.

| Operations | Replicas | Visible characters | Full log | Compacted, after `VACUUM FULL` | Reduction |
|---|---|---|---|---|---|
| 20,000 | 64 | 9,631 | 4.96 MB | 0.40 MB | **91.9%** |
| 100,000 | 323 | 51,273 | 24.6 MB | 0.84 MB | **96.6%** |

Keeping 100 instead of 1,000 recent operations gave the same result, as section 6.3 predicts.

What these numbers do not say:

- **Plain `VACUUM` does not return the space.** Without `VACUUM FULL` the files were only 9% to 16% smaller, because deleted rows leave free space inside them. New rows reuse it, so the log stops growing, but the files only shrink after `VACUUM FULL` (which locks the tables) or a tool such as pg_repack.
- **Small documents are not compacted at all.** Under 1,000 operations nothing changes, so the reduction is 0%.
- **One workload.** Pasting large blocks gives fewer, larger rows and a smaller reduction.

The unique index stays. Dropping it would save about 40% of the *remaining* log, which is now small, and it protects against a bug in duplicate detection.

## 7. Frontend design

### 7.1 Editor

| Option | Verdict |
|---|---|
| `<textarea>` | Cannot draw remote cursors; loses selection on remote updates |
| `contenteditable` by hand | Input methods, paste and mobile keyboards become the project |
| **CodeMirror 6** | Recommended. Transaction-based, with decorations for cursors. Use it as a view only, without its collaboration package |

This is one additional dependency. The reason is that the alternative spends your effort on browser quirks and not on distributed systems.

### 7.2 Layers

```
CodeMirror ⇄ binding ⇄ RgaReplica ⇄ SyncClient ⇄ WebSocket / IndexedDB
                                        |
                      small store → React (status, presence list)
```

React never holds the document text. Typing should not trigger a React render.

### 7.3 Optimistic updates without double application

The local edit is applied to the replica immediately, with its final, permanent ID. There is no temporary ID to replace later. When the server confirms:

- **The operation itself comes back** in log order. The replica recognises the ID and changes nothing; the client removes it from the outbox and advances its cursor.
- **A `progress` message** answers a resend that was already stored. It only clears the outbox.

The more likely source of double application is the editor binding. A remote change is written into CodeMirror, which fires a change event, which looks like typing and generates a new operation. Every remote transaction must carry an annotation that the local-change listener ignores.

Other binding traps, and what the client does about them:

- **Offsets.** CodeMirror counts UTF-16 units while elements are code points. The TypeScript replica accepts UTF-16 offsets, so nothing is converted. A browser may report that only the second half of an emoji changed; the binding widens such a change to the whole character.
- **Line breaks.** CodeMirror normally treats `\r\n` as one line break, while the document holds two characters. The binding makes `\n` the only line break and converts pasted text.
- **Input methods.** A composition survived remote edits in the same line and in another one. This was tested with Chrome's simulated input method, not with real ones or on a phone.
- **Detection.** After each remote change the client compares the lengths of editor and replica, and stops if they differ.

**Undo** should reverse only your own edits. CodeMirror's history can exclude remote transactions, and an undone deletion becomes a new insert with new IDs, because tombstones never come back.

### 7.4 Cursors and presence

Implemented in M9 (`PresenceBoard` in the client, presence in `DocumentSession`).

- **Anchored to characters.** A cursor is anchored to an **element ID**, not an index, so it stays in place as others type. If that element is deleted, it is drawn at the nearest visible position to the left. A position is named by the character to its left, or by null at the start.
- **Temporary.** Presence goes through Redis but never PostgreSQL. Each instance remembers the latest presence of everyone on a document, so that a newcomer sees the others at once. Clients send at most 5 updates per second and repeat the last every 10 seconds. A presence not heard from for 30 seconds is dropped, and leaving sends a `gone` message at once.
- **Ahead of its text.** Presence can arrive before the operation that created its anchor, so it is held until the anchor exists.
- **Typing sends no presence.** Every keystroke moves the cursor, so naively presence would double the traffic. Instead, receivers move an author's cursor to the end of each insert by that author's replica, or to where a delete was. A client sends presence only for moves that typing does not explain: clicks, arrow keys and selections.
- **One person, several cursors.** Presence is keyed by connection, so two tabs show as two cursors.
- **Names are not checked.** Anyone with a link can call themselves anything. Showing who really edited needs accounts, which are out of scope.

A server drops presence that arrives less than 50 ms after the previous one from the same connection. A misbehaving client could otherwise make the server send its traffic to everyone.

### 7.5 Status shown to the user

"Saved" appears only when the outbox is empty **and** the socket is live. A false "saved" is the worst bug this UI can have. Otherwise the page says that it is opening, saving, offline with *n* changes kept on this device, or stopped. If IndexedDB fails, it says that closing the page would lose them, and the browser asks before closing.

Text typed while offline is blue and turns black once everything is saved.

### 7.6 The CRDT exists twice

Java and TypeScript implementations can disagree, which no single-language test will find. `conformance/rga-v1.json` holds 208 cases that both must pass; `conformance/README.md` describes them. They include shuffled and duplicated deliveries, replica IDs on both sides of the signed-comparison boundary, emoji, and counters beyond 32 bits.

The cases also replay **local edits** and require the exact operation each should produce. Section 8.2 shows why: a broken clock cannot be detected from finished operations.

I checked the vectors with a throwaway JavaScript implementation written only from the documented rules. It passed all 208. Versions with a typical mistake did not (measured):

| Mistake | Cases failing the most affected check | Caught by |
|---|---|---|
| UUIDs compared as signed | 144 | Schedules, sessions |
| UTF-16 units used as characters | 155 | Schedules, sessions |
| Tie-break reversed | 158 | Schedules, sessions |
| Clock ignores other replicas | 108 | Sessions only |
| Counters truncated to 32 bits | 1 | The large-counter case only |
| Varints decoded with bitwise operators | 1 | The large-counter case only |

## 8. Testing strategy

### 8.1 Unit tests

Every row of the table in section 3.7, plus ID ordering, run splitting, buffer limits, clock rules, code-point handling, and encode/decode round trips.

### 8.2 Property-based tests

**Generate histories, not random operations.** Independent random inserts almost always refer to missing elements and test little. Simulate 2 to 5 replicas that edit their own current state and occasionally sync. Then deliver the resulting operations under random order, duplication and delay.

| # | Property |
|---|---|
| P1 | Any two delivery schedules of one history give identical state: IDs, order and tombstones, not only visible text |
| P2 | The result equals a deliberately naive tree-walk implementation |
| P3 | Applying everything twice equals applying it once |
| P4 | Snapshot at any point plus the remaining operations equals full replay |
| P5 | Decode(encode(state)) equals state, and later operations behave the same |
| P6 | Relative order of two elements never changes once both exist |
| P7 | The pending buffer is empty after full delivery |
| P8 | An inserting user sees the text at their cursor |

P1 alone is weak: replicas can agree on a wrong document. P2 and P8 close that hole.

P1 to P3 and P6 to P8 are implemented in `ConvergencePropertyTest`, and P4 and P5 in `SnapshotPropertyTest`. Each property test makes 10,000 tries per build with a fresh random seed that is printed for replay. A further 300 tries use sessions of 300 to 600 steps.

10,000 trivial histories would meet the number and prove little, so the build also fails if the generator stops producing hard cases. One measured run:

| Case | Share of histories | Build fails below |
|---|---|---|
| Concurrent inserts after the same character | 82% | 70% |
| Insert after a character someone else concurrently deleted | 43% | 30% |
| Operations still waiting when delivery is cut at a random point (P7) | 48% | 35% |

Histories had up to 40 steps: 56% had 10 or more operations, and 3% had none.

**Testing the tests.** I injected 19 bugs into a copy of the code, one at a time, and ran only the property tests. All 19 were caught. The informative ones (measured):

| Injected bug | P1 schedules agree | P2 matches reference | P8 lands at cursor |
|---|---|---|---|
| Clock ignores other replicas | missed | **missed** | caught |
| Tie-break reversed | missed | caught | missed |
| UUIDs compared as signed | missed | caught | missed |
| Tombstone keeps its content | missed | caught | missed |
| Scan stops one element early | caught | caught | missed |
| Dependencies dropped, not held | caught | caught | missed |

- **P1 missed 6 of the 19 bugs**, as section 3.6 predicts.
- **P8 is the only property that catches the clock bug.** I had predicted P2 would too. The reference builds the tree from the IDs it is given, so it cannot tell that an ID was badly chosen.
- **P2 catches the signed comparison** only because the reference deliberately compares IDs as text. The cross-language vectors in section 7.6 are still needed for the TypeScript side.
- **P3 and P6 caught nothing that P1 or P2 missed.** They are kept because their failures point directly at the cause.

**Snapshot code.** Of 21 further injected bugs, 17 were caught at first. Three exposed real gaps in the tests, now closed: the restored length was never compared, no number was ever exactly 128, and no test used a huge count. The last one showed that a check was redundant, so it was removed. The lesson is that random histories rarely reach numeric boundaries, so those need explicit tests.

These results are evidence about the tested cases. They are not a proof about all histories.

**Coverage.** 90% line and branch on `crdt-core` with JaCoCo, as a CI gate. Coverage shows what ran, not what was checked.

### 8.3 Integration tests

Real PostgreSQL and Redis through Testcontainers, with two server instances in one test process.

The log tests in M4 cover parallel writers on two instances, simultaneous resends, a lost commit reply, a writer dying mid-transaction, and the database process being killed while clients write. I injected 15 bugs into a copy, including sequence-based numbering, and all were caught. One survived at first because the test had damaged a second row that raised the same error; it now checks the message.

The server tests in M5 use scripted clients that follow PROTOCOL.md and record any broken promise, such as a gap in the sequence. They cover 20 editors with dropped connections, offline edits, a client that stops reading, a stalled database, two instances on one log, and a separate server process killed four times while 8 clients type. Of 23 injected bugs, 19 were caught at first. The other four needed a failure or a race at one exact moment, so `DocumentSessionTest` now runs sessions on the calling thread with injected commit failures, where such moments are reproducible. All 23 are caught.

**A bug the Java tests missed.** Every test passed while any message with a non-ASCII character froze its connection, with no error anywhere. The cause was an optimisation of ours: a 1-byte buffer for binary messages, which Tomcat also uses to decode text. The scripted clients only typed `ab`. A 10-line JavaScript client following the README found it. Two lessons: test data must include every kind of text a user can type, and at least one check must go through a client that shares no code with the server.

Two limits of these tests. Killing the process does not simulate a power failure, because the operating system keeps its cache. And Testcontainers starts PostgreSQL with `fsync=off` unless told otherwise; we turn it on, or any durability or latency result would be meaningless.

M7 added two instances on one log with a real Redis. With polling turned off, a client that never writes still receives everything from the other instance, which proves the Redis path. Pausing the Redis container, which leaves connections open but silent like a network partition, shows polling taking over and Redis resuming afterwards. An instance also starts while Redis is unreachable and connects later. The browser tests run two instances too, with 20 writers reconnecting to either one at random while one crashes. I injected 11 bugs into the fan-out code, one at a time. Seven were caught at first, and the four survivors were instructive:

- **A check that could never fail**: whether a message ends where its header says. Both come from the same page, so the check was removed.
- **Republishing operations learnt from another instance**: harmless, since receivers drop repeats. It only wastes traffic.
- **No retry when Redis refuses the first connection**: a paused container accepts connections and stays silent, so the test never saw a refusal. A small proxy that refuses and cuts connections now covers this.
- **An empty message read as operations**: the session failed, clients reconnected, and everything still converged. Recovery hid the bug. The adapter is now tested on its own, and the two-instance test fails if any client is ever disconnected.

With these tests all are caught, except the harmless one. The lesson repeats M5's: a system built to recover can pass convergence tests while it is failing, so tests must also check that recovery was not needed.

M8 tests compaction from three sides. Random histories must load identically after any number of compactions, also while writers, two compactors and a reader race each other, and with a damaged newest snapshot. A server that compacts every 100 operations must serve clients that drop connections, a newcomer, and a client whose edits were based on operations since deleted. The browser tests compact every 50 operations throughout, and one checks that a returning browser really received a snapshot. In the client's random sessions the simulated server compacts too.

I injected 16 bugs into the M8 code. Ten were caught at first. Five of the six survivors were real gaps, all in situations the tests never created: a remote edit arriving while one of ours was pending, two emoji sharing their first half, more than 10,000 edits waiting at once, a document due at exactly the interval, and a pending edit from a *new* page load that refers to lost text. All five are caught now. The sixth survivor removes the check that a new snapshot reads back correctly. That check can only fail if the snapshot code is broken, which its own tests and the shared vectors cover, so it stays as a safeguard that no test exercises.

The full plan:

| Scenario | Must show |
|---|---|
| Two instances, clients on each | Convergence |
| Redis messages dropped, including the last one | Recovery by gap and by poll |
| Redis stopped and restarted | Degraded, then recovered |
| PostgreSQL paused | No acks and no loss on resume |
| Instance killed between commit and publish | Other instance catches up |
| Parallel writers on one document | Contiguous sequence in commit order |
| Client offline across a truncation | Merge through the snapshot |
| Resend after truncation | Deduplicated by `replica_progress` |
| Join during heavy editing | No missed operations |

**Client tests (M6).** Four layers, each covering what the one below cannot:

| Layer | Covers |
|---|---|
| Shared vectors | Same algorithm as Java, all 208 cases |
| Simulated network, 300 random sessions per run | Lost connections, data that arrives after a reconnect, closed pages, resending |
| Editor binding, 3,000 random steps per run | Offsets, broken emoji, undo mixed with remote edits |
| Chrome against the real server | Typing, pasting, composition, a killed server, a reload while offline, 20 writers with dropped connections |

I injected 37 bugs, one at a time, and ran the first three layers: 31 were caught at first. The other six exposed gaps that are now closed, and all 37 are caught. The simulator itself had a gap too: a check on how often duplicates occur failed at zero, because real duplicates need data from an old connection to arrive *after* the new one, which it did not model.

### 8.4 Performance

**Percentiles.** If p95 is 80 ms, 95% of samples took 80 ms or less. Percentiles cannot be averaged across machines; merge histograms. Report p50, p95, p99, maximum and sample count.

| Metric | From → to |
|---|---|
| CRDT apply | Inside `integrate`, with JMH |
| Server processing | Frame received → acknowledgement queued |
| Database commit | Transaction start → commit returns |
| Redis fan-out | Publish → received by the other instance |
| **Client-to-client sync** | Key event scheduled on client A → applied on client B |

Only the last is the "under 100 ms" target, and it must be quoted with its network conditions. Loopback results say nothing about internet latency, so also run with injected delay.

**Harness.** A Node program reusing the real client sync code, with all virtual clients on one machine so that one clock times both ends. Three rules keep it honest:

1. Send on a fixed schedule and measure from the **intended** send time. Waiting for replies before sending hides stalls; this error is called coordinated omission.
2. Record the harness's own event-loop delay, and discard runs where it is significant.
3. After every run, check that all clients converged. A fast system that lost data has failed.

**Fan-out is the predicted bottleneck (estimate).** At 5 keystrokes per second each:

| Editors | Operations in per second | Frames out, unbatched | Frames out, 25 ms batches |
|---|---|---|---|
| 50 | 250 | 12,500 | 2,000 |
| 100 | 500 | 50,000 | 4,000 |
| 200 | 1,000 | 200,000 | 8,000 |

Unbatched fan-out grows with the square of the editor count. A short batching window makes the frame count linear, for up to 25 ms of added latency. Payload bytes still grow quadratically. Build batching with a configurable window, then measure both settings.

#### Measured in M9

The harness is `client/load` (`npm run load`). Each virtual editor types 5 keystrokes per second on a fixed schedule, from a random phase, for a 10-second warm-up and 30 measured seconds. One server instance, PostgreSQL in Docker with `fsync` on, and the harness all ran on this machine (Apple M1, 8 cores, 8 GB). Over loopback, with WebSocket compression on:

| Editors | p50 | p95 | p99 | Max | Samples |
|---|---|---|---|---|---|
| 50 | 4.9 ms | 10.9 ms | 45.7 ms | 101 ms | 147,000 |
| 100 | 8.0 ms | 16.1 ms | 43.5 ms | 132 ms | 297,000 |
| 200, three runs | 14.1 to 14.6 ms | 47.6 to 56.9 ms | 83.9 to 99.4 ms | 172 to 230 ms | 597,000 each |

With 40 ms added in each direction, as for a server 80 ms away:

| Editors | p50 | p95 | p99 | Max |
|---|---|---|---|---|
| 50 | 87.3 ms | 92.7 ms | 108 ms | 171 ms |
| 200 | 99.4 ms | 148 ms | 181 ms | 274 ms |

Every run converged: all observers and a fresh reader ended with identical text.

What the numbers show:

- **The target holds over loopback, up to 200 editors.** p95 stays under 100 ms, and even p99 does in all three runs at 200.
- **A real network adds two trips** (to the server and on to the reader), which the system cannot remove. With 80 ms round trips, p95 at 200 editors is 148 ms. "Under 100 ms" is therefore a statement about the server's share, or about users close to it, not about the internet in general.
- **Batching happens by itself.** Observers received 160 to 240 messages per second, not the 1,000 an unbatched design would send at 200 editors: operations that arrive during a commit share the next one (section 4.2). The batching window proposed above was therefore not built.
- **Compression costs nothing measurable here.** Each message is compressed once per recipient, which the profile showed. Turning it off made latency no better (p95 at 200 editors: 67 ms off, 56 ms on, one run each), so it stays on.

How the method changed, since the first numbers were wrong:

- **The harness, not the server, was the limit at first.** In the first version every virtual editor was a full replica applying all edits. At 200 editors that is 200,000 applications per second on one laptop. Latency at 200 editors came out at 5 to 8 seconds, and the event-loop delay looked healthy, because a busy worker keeps its timers on time while socket data waits unread. Measuring how busy each worker was showed 97%, and doubling the workers made it worse. Those runs are discarded.
- **Now 20 observers are real clients** (`SyncClient`), and all latency is measured on them. The other editors are light writers: they type at the same rate and read every message the server sends them, but do not apply other people's edits. The server sees the same connections and the same traffic. The busiest worker was then 21%, 42% and 77% busy at 50, 100 and 200 editors.
- **A profile then found a step quadratic in the batch size** (the reply to each submission rebuilt a set of every stored operation). It was not the limit at these loads, and it is fixed.

What they do not show: several server instances under load, a real network with loss or jitter, a larger machine, or documents of more than about 50,000 characters, where both client and server walk longer lists (section 3.9).

## 9. Roadmap

Each milestone ends with passing tests and something you can explain.

| # | Milestone | Done when |
|---|---|---|
| M0 | Build skeleton, CI on JDK 17 | Empty modules build in GitHub Actions |
| M1 | `crdt-core`: IDs, insert, delete, buffer | Unit tests pass; every case in 3.7 covered |
| M2 | Property tests and reference oracle | P1 to P3 and P6 to P8 at 10,000+ tries; injected bugs caught; coverage measured |
| M3 | Snapshot codec and test vectors | P4 and P5 pass; vectors exported |
| M4 | PostgreSQL log | Parallel-writer, duplicate and replay tests pass |
| M5 | WebSocket server, single instance | Scripted clients converge, including after a kill |
| M6 | TypeScript CRDT, sync client, editor | Vectors pass; two browsers edit live |
| M7 | Redis and two instances | All Redis failure tests pass |
| M8 | Offline, compaction | Offline-across-truncation test passes; storage measured |
| M9 | Presence, load tests, tuning | Latency report at 50, 100 and 200 editors. **Done 2026-12-20**, section 8.4 |

The CRDT comes first because every later layer assumes it. Redis comes after the browser client because a single instance is already a useful system, and gaps are easier to debug when only one new thing can cause them.

## 10. Risks

Ordered by how much damage they do and how hard they are to notice:

| # | Risk | Why it is nasty | Mitigation |
|---|---|---|---|
| 1 | Java and TypeScript disagree | Appears only for certain ID pairs | Shared vectors; text comparison |
| 2 | Reused replica ID | Permanent divergence, invisible at first | New ID per page load; server checks ownership |
| 3 | Sequence visible out of commit order | Rare silent loss under load | Row lock; parallel-writer test |
| 4 | Lost last Redis message | Demo works; document sticks until the next edit | Head polling; a test that drops it |
| 5 | Bad operation in the log | Breaks every replica on every load | Validate before commit |
| 6 | Editor feedback loop, offset errors | Duplicated or misplaced text | Annotated transactions; emoji and paste tests |
| 7 | Truncation removes deduplication | Appears only after compaction plus a resend | `replica_progress`; dedicated test |
| 8 | Tests that cannot fail, especially convergence-only tests | False confidence | Oracle; injected bugs; case statistics |
| 9 | Fan-out cost at 200 editors | Quadratic | Batching; measure |
| 10 | Memory growth from tombstones | Slow, depends on document age | Run encoding; measure |

For production monitoring, compare a hash of replica state at equal `server_seq` across instances and clients with empty outboxes. It is cheap and is the only direct detector of divergence in the field.

**Memory is a limit today.** At 98 bytes per character, deleted ones included, a million-character document takes about 100 MB on every instance that has it open. Anyone with edit access can create one, and nothing stops them yet. Block storage (section 3.9) or a size limit must come before any public deployment.

**An expired token strands its outbox.** A new link means a new user, and the server does not let one user continue another's replica. Someone who stays offline past the token's lifetime must copy their text by hand. Renewing a token for the same user would fix this.

**Gap in the brief: authentication.** It specifies none, yet validation depends on knowing who owns a replica ID. I propose a minimal signed token with per-document access, and an `Origin` check on the WebSocket handshake. Full account management stays out of scope.

**Out of scope for version 1:** rich text, tombstone removal, version history, multi-region.

## 11. Decisions needed

| # | Decision | Recommendation |
|---|---|---|
| D1 | jqwik version, given its policy on AI coding agents from 1.10 | **Decided 2026-12-16: pin 1.9.3**, which predates the policy |
| D2 | Truncate the log, or archive it | Truncate with a retained tail. **Implemented this way in M8**; say if history must be archived instead |
| D3 | RGA or Fugue | RGA, with interleaving documented |
| D4 | Editor component | **Decided 2026-12-17: CodeMirror 6**, as a view only |
| D5 | Authentication | **Decided 2026-12-16: a minimal signed token** per user and document, without accounts |

D2 and D3 are open.

## References

1. Attiya, Burckhardt, Gotsman, Morrison, Yang, Zawirski. *Specification and Complexity of Collaborative Text Editing.* PODC 2016. <https://software.imdea.org/~gotsman/papers/editing-podc16.pdf>
2. Roh, Jeon, Kim, Lee. *Replicated abstract data types: Building blocks for collaborative applications.* JPDC, 2011. Cited through [1], [3] and [4]; I did not read it directly.
3. Gomes, Kleppmann, Mulligan, Beresford. *Verifying Strong Eventual Consistency in Distributed Systems.* OOPSLA 2017. <https://arxiv.org/abs/1707.01747>
4. Weidner, Kleppmann. *The Art of the Fugue: Minimizing Interleaving in Collaborative Text Editing.* IEEE TPDS, 2025. <https://arxiv.org/abs/2305.00583>
5. Redis documentation, *Pub/Sub*. <https://redis.io/docs/latest/develop/pubsub/>
6. Spring Boot support dates. <https://api.spring.io/projects/spring-boot/generations>
7. jqwik user guide. <https://jqwik.net/docs/current/user-guide.html>
