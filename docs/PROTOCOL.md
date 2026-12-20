# WebSocket protocol, version 1

Clients connect to `/ws` and exchange JSON text messages. A message may have at most 65,536
characters, so a larger paste must be split into several inserts.

## Getting access

| Request | Result |
|---|---|
| `POST /api/documents` with `{"title": "..."}` | `{"documentId", "token"}` for a new document |
| `GET /api/documents/{id}` with `Authorization: Bearer <token>` | `{"documentId", "title"}` |
| `POST /api/documents/{id}/tokens` with `Authorization: Bearer <token>` | Another token for the same document, to give to someone else |

Each token stands for one new user and one document, and lasts 30 days by default. The server keeps
no record of tokens, so **a token cannot be revoked**. A token begins with the document ID and a dot;
treat the rest as opaque. Put tokens in the URL fragment of a share link
(`#...`), which browsers do not send to servers, and never in a path or query.

## Client to server

| Message | Meaning |
|---|---|
| `{"type":"hello","protocol":1,"token":"...","cursor":41,"epoch":1}` | Must come first. `cursor` is the last `seq` applied, or 0 |
| `{"type":"ops","replicas":[...],"ops":[...]}` | New or resent operations, at most 1,000. Only after `ready` |
| `{"type":"ping"}` | Send about every 15 seconds. After 45 silent seconds the server disconnects |
| `{"type":"presence","name":"Asha","replica":"...","anchor":[12,"..."],"head":null}` | Where your selection is. Each end is named by the character to its left as `[counter, replica]`, or null at the start. `replica` is your current replica. At most every 200 ms; repeat every 10 seconds. The server drops presence sent less than 50 ms after the previous one |

## Server to client

| Message | Meaning |
|---|---|
| `{"type":"ops","from":42,"replicas":[...],"ops":[...]}` | Operations 42, 43, ... of the log, always directly after the client's cursor |
| `{"type":"snapshot","seq":40,"data":"UkdB..."}` | Replaces the client's state with operations 1 to 40, because the server no longer keeps some after the client's cursor. `data` is the snapshot format of `SnapshotCodec`, in Base64. Operations from 41 follow |
| `{"type":"ready","seq":57,"epoch":1}` | The client is up to date and now receives live operations |
| `{"type":"progress","replica":"...","clientSeq":7}` | Operations 1 to 7 of that replica are stored. Sent when a submission held duplicates or skipped a number |
| `{"type":"pong"}` | Reply to `ping` |
| `{"type":"presence","session":"...","name":"Asha","replica":"...","anchor":...,"head":...}` | Someone's selection. `session` identifies one connection, so one person in two tabs appears twice. Hold it until the characters it names have arrived, and drop it after 30 seconds without news |
| `{"type":"presence","session":"...","gone":true}` | That connection closed |

## Operations

Replica IDs are listed once per message in `replicas`; everywhere else a number refers to that list.
`by` and `seq` are the author's replica and its own operation number: 1, 2, 3 and so on, without gaps.

```json
{"by":0,"seq":7,"type":"insert","id":[12,0],"origin":[11,1],"text":"hello"}
{"by":0,"seq":8,"type":"delete","ranges":[[3,1,2]]}
```

`id` and `origin` are `[counter, replica]`, with `origin` null at the start of the document. A range is
`[counter, replica, length]`. The shape matches the [conformance vectors](../conformance/README.md).

## Client rules

1. Apply a local edit at once and keep it in an outbox.
2. The author receives its own operations back. **That is the acknowledgement**: remove from the
   outbox everything of that replica up to the received `seq`. Applying it again changes nothing.
3. On `ready`, send the whole outbox in order. Repeating operations is always safe.
4. On `progress`, remove up to `clientSeq`. Later operations already sent on this connection are still
   on their way, so do not send them again. If the next one you hold is not `clientSeq + 1`, the server
   has lost operations that you no longer have: stop and show the problem.
5. Use a new replica ID for every page load. Keep old outbox entries under their old ID, in their
   original order, and send them with the token they were written under: the server ties a replica to
   the first user who writes with it.
6. If nothing at all arrives within 10 seconds of a `ping`, treat the connection as lost and
   reconnect. A connection can stall without closing. Do not insist on the `pong` itself, which can
   queue behind a long catch-up.
7. On `snapshot`, replace your state with it, keeping your replica ID and operation numbers, then
   apply your outbox again. Outbox entries may have to wait for characters in the operations that
   follow. If any are still waiting at `ready`, the server lost what they refer to.
8. Typing needs no presence message. On receiving an operation, move the cursor of every session
   with that `replica` to the end of the inserted text, or to where the deleted text was.
9. Keep at most a few thousand operations in flight. The server ends connections with 1013 when more
   than 20,000 are waiting for one document.

## Close codes

| Code | Meaning | What the client should do |
|---|---|---|
| 1001, 1006 | Server stopped or connection lost | Reconnect with a growing, randomised delay |
| 1013 | Temporary problem, such as the database | Same |
| 4400 | Broken message | Stop and report a bug |
| 4401 | Token missing, invalid or expired | Ask for a new link; keep the outbox |
| 4408 | The client reads too slowly | Reconnect |
| 4409 | The cursor is not valid here | Drop server state, start from cursor 0, keep the outbox |
| 4422 | An operation can never be accepted | Stop and show the problem; resending cannot help |
