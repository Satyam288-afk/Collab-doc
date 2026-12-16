# Conformance vectors, version 1

`rga-v1.json` defines correct behaviour for every implementation of the CRDT. Java checks it on each
build, and the TypeScript client must pass it too. Expected documents come from a separate reference
implementation, not from the code being tested.

Each of the 208 entries has:

| Field | Meaning |
|---|---|
| `replicas` | Replica IDs. Everywhere else a replica is an index into this list |
| `operations` | Inserts: `id` and `origin` as `[counter, replica]`, `origin` null at the start of the document. Deletes: `ranges` as `[counter, replica, length]` |
| `session` | What each replica did, in order. `op` is an index into `operations` |
| `schedules` | Delivery orders to a fresh replica, with repeats |
| `elements` | Expected result in document order: `[counter, replica, codePoint]`, or -1 if deleted |
| `text` | Expected visible text |
| `snapshot` | Expected snapshot bytes in Base64. The format is documented in `SnapshotCodec.java` |

An implementation must do all of these:

1. **Replay `session`.** For `insert` and `delete`, perform the local edit and check that it produces
   exactly that operation. This is the only check that catches a clock that ignores other replicas.
2. **Deliver each of `schedules`** and compare `elements` and `text`.
3. **Decode `snapshot`** and compare `elements`, then encode and compare the bytes.

`at` and `count` are in Unicode code points, not UTF-16 units. Counters go up to 2^53 - 1, so
JavaScript bitwise operators must not touch them.

After an intended format change, regenerate the file and review the difference:

```bash
./mvnw verify -Dvectors.write=true
```
