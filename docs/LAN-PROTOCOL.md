# Todos-Mac integration for Android

[Todos-Mac #6](https://github.com/hbmartin/Todos-Mac/pull/6) implements capability negotiation, bridge reports and persistent revocation for Android. [Todos-Mac 07875fc](https://github.com/hbmartin/Todos-Mac/tree/07875fce20b56ea31da1b6fcd4acdb1759161dc0) remains the legacy compatibility fixture. Both use [schema v1](SCHEMA.md) and six-digit PIN enrollment.

## Discovery and pairing

Advertise `_todos-sync._tcp.local.` with TXT `version=1`, `name` and `fp` (the first 12 lowercase hex characters of the certificate fingerprint). Use the bound port. The default is TCP 47321, configurable via `TODOS_PORT` or `SyncPort`. If busy, show and advertise the fallback port. Android also accepts a hostname, IPv4 address or bracketed IPv6 address with an optional port. A user can change the VPN endpoint without pairing again.

Android asks for local network access on API 37+ before discovery or dialing. It prefers the Bonjour target hostname and advertised port when Android exposes the name. The name gets a 350 ms head start during pairing and sync. On failure or after that interval, Android can try the discovered IP addresses. For sync, the last verified fallback address, configured VPN address and original pairing endpoint are also eligible. Android remembers the verified `.local` route and the last verified fallback address independently. Replacing or clearing the VPN address removes cached copies of the old setting. A discovery hint never establishes identity. Establish one sync transport and ping every 20 seconds.

### Resolving `.local` names during sync

Each DNS caller has one three-second budget starting when it calls the resolver. This includes waiting for the resolver lock, waiting for a slot, resolving the name and retrying expired work. A query expires 45 seconds after submission, including time in the queue. Device sleep ages queries and answers. A worker skips an expired query before calling Android. On wake or completion, the resolver checks all queries for that name. If none can still answer, callers with time left can share a replacement. An expired query cannot overwrite the replacement.

Each network resolver has five workers, 16 queue slots and room for 32 tracked lookups. At most two queries can be outstanding for one name, including canceled native calls that have yet to return. Absolute and relative spellings share this limit but keep separate answers. A later dial can add a backup once a query has been pending for three seconds. Backups leave a worker for another name. If none can be spared, the dial waits for the earlier query and sends its own as soon as it can.

Ending a dial stops its callers from waiting, submitting queries or marking answers used. This applies even if an IP candidate wins after a DNS caller times out. While the network resolver is active, native calls that have already started can finish. Queued work follows the outcome of the dial.

| Dial outcome | Queued queries |
| --- | --- |
| Retryable failure (`OFFLINE`) | Keep submitted queries for automatic reconnection. Only a dial created after the failure can take over this work. The original expiry still applies. |
| Connection established, dialer closed, access rejected or revoked, or Mac update required | Discard queries unless another active dial needs them or they are still reserved for reconnection. This applies even if a worker just took them off the queue. |

### Network changes and answer selection

Before each dial that uses `.local`, including automatic retries, Android checks the default network, the connected networks, and any known change in the default network's reported transport types. A detected change starts fresh lookups on separate workers. When the default is a VPN or its capabilities are unavailable, the route can change without a detected change. Each dial then discards addresses already tried. A dial that was replaced before its DNS wait ended does not count as having tried one.

A VPN dial that finds an unused answer from an earlier route waits for a slot to send its own query. It can use the reserved worker only while that answer is fresh. Withdrawing a queued check leaves the earlier answer available for the next dial to validate. If the check fails with an ordinary DNS error or the three-second wait ends, the dial may fall back to an answer that was fresh when it started waiting. An unused answer expires after 35 seconds. If it expires during the wait, the dial can still use it for less than three seconds past expiry, even if cache cleanup removed it. Android checks the age again when the caller resumes. If the answer is too old by then, the dial looks again in whatever remains of its three-second wait.

If the earlier answer had already expired when the dial started waiting, it cannot serve as a fallback. A pending query from the previous route can still prompt a new query under the usual worker reserve. A dial that joins a pending query without needing its own uses the first answer it receives.

An active query on the current route that reports `SecurityException` immediately fails that hostname lookup, even if the query aged out during sleep. The denial invalidates all earlier answers for that name, including an answer a dial already accepted. Callers already waiting for that name cannot retry, fall back or take a later answer. This includes a caller that wakes after its successful lookup left the cache. Callers waiting directly on the denied lookup and other waiters with time left receive the original exception as the cause. A caller out of time while waiting for a slot still times out.

A new call after the denial can check permission again, even in the same dial. The resolver shares denial state across callers and accepted answers for each name. It detaches that state on denial and releases it when the last caller or dial lets go. This lets the resolver notify delayed callers without keeping a history of DNS answers beyond the 32 tracked lookups. Other names and IP candidates remain independent. A denial from a retired query or a previous route cannot fail a new lookup. Unavailable network capabilities alone indicate an unknown route.

Candidates for the same hostname in one dial share the first eligible answer the dial accepts, including a fallback. Selection and acceptance use the same clock reading. Acceptance wakes candidates waiting for a worker or a DNS result. Reuse ends exactly two seconds after first use. A slow validation query can still finish and supply a newer answer to a later dial.

When a VPN route check replaces a dial, the older dial stops waiting for a DNS slot. Lookups already sent can still finish. An answer tried before a route check is retired even if an older dial still holds it.

### PIN exchange

Use the [existing binary PIN exchange](https://github.com/hbmartin/Todos-Mac/blob/07875fce20b56ea31da1b6fcd4acdb1759161dc0/docs/LAN-PROTOCOL.md) implemented in [PinPairing.kt](../sync-core/src/main/kotlin/PinPairing.kt). A pairing socket uses a fresh TLS context, `X-Todos-Pair: 1`, and no bearer credential. Keep the actual leaf DER for the exchange. The six ASCII digits, including leading zeros, are valid for one two-minute window. Three failed proofs, Cancel, opening a replacement window or successful use invalidate the window.

Verify the returned link against the observed full certificate fingerprint and port. Persist the credential encrypted using Android Keystore, outside backups. Close the enrollment socket. Android accepts no link or QR input. The CLI also supports link import via stdin or a hidden prompt. The Android PIN form opens sockets after submission, allows up to 18 seconds for the exchange including DNS, and sends one proof on the first route with a usable challenge.

## Authenticated WebSocket upgrade

Use `wss://host:port/` with the exact enrolled SHA-256 leaf certificate digest and a valid certificate period. Pin before sending credentials. Never follow redirects. The Android upgrade request adds a comma-separated capability list.

```http
Authorization: Bearer <paired secret>
X-Todos-Features: reminders-v1,revocation-v1
```

On a successful authenticated upgrade, return the intersection of requested and supported tokens in a single header. For a compatible Mac, the relevant response fields look like this.

```http
HTTP/1.1 101 Switching Protocols
X-Todos-Sync-Device: <non-secret device id>
X-Todos-Features: reminders-v1,revocation-v1
```

Ignore unknown tokens and whitespace around commas. Clients that omit the request header keep ordinary Automerge behavior. Android closes before joining and shows **Update Todos-Mac** if either capability is absent. The JVM CLI permits the legacy response unless `TODOS_REQUIRE_FEATURES=1` is set. During a race, ordinary failures and incompatible upgrades wait for the other candidates. Only the winning transport can deliver frames. Keep the encrypted pairing and existing local changes on upgrade failure.

After upgrade, exchange Automerge Repo v1 `join`, `peer`, `request` and `sync` frames as before. Send one binary CBOR map per WebSocket message, at most 16 MiB, using the bare document ID without `automerge:`. Create fresh peer sync state on reconnect. Save incoming changes on the Mac before advertising those heads. The phone compares the exact set of hashes in incoming request or sync data with its local heads and forgets remote heads on disconnect.

## Reminders status

The Mac sends the following dedicated CBOR map only to authenticated peers that negotiated `reminders-v1`. This JSON representation illustrates the fields.

```json
{"type":"todos-bridge-v1","documentId":"<bare document ID>","state":"attention"}
```

Send the current state immediately after peering and on each transition. Repeat it after reconnect. Report `attention` while the Reminders bridge has an unresolved problem, including a failed save awaiting retry. Send `healthy` after recovery. Keep error text, diagnostics and list names on the Mac. This is a general report for the paired document. It never increments, decrements or confirms pending actions.

Android consumes these frames before passing other traffic to Automerge. A wrong document ID or unknown state ends that connection without clearing the last warning. A disconnect marks the cached warning stale. Only a valid `healthy` report clears it. **Synced with Mac** and **Check Reminders on your Mac** can appear together.

## Confirmed revocation

Record revocation before closing connections. Keep a persistent record keyed by the same credential digest used for lookup. Retain it across restarts while this host identity is in service so an offline phone can learn about the revocation. Discard the active authorization and stop serving the document. Never store raw bearer tokens for this purpose.

- For each connected client that negotiated `revocation-v1`, send a WebSocket close frame with code `4003` and exact reason `revoked`. Flush the close frame before dropping the transport.
- On a later pinned upgrade with a known revoked credential and `revocation-v1` requested, reject before upgrade with the following response. The Swift listener emits the marker in the HTTP upgrade layer.

```http
HTTP/1.1 403 Forbidden
X-Todos-Revoked: 1
Content-Length: 0
```

Unknown credentials get a generic rejection without the marker. Android treats a generic 400, 401 or 403 as rejection. A timeout, lost network, certificate mismatch or any other close reason cannot confirm revocation. Only either explicit signal from the pinned Mac produces **Pairing revoked**. Android remembers the revocation across restarts, stops using the credential, retains the local document and offers a new PIN pairing for the same document.

## Acceptance checks

1. Run `scripts/interop-test.sh` with the legacy Swift host, then run it against main with `TODOS_REQUIRE_FEATURES=1`. Verify wrong, correct and consumed PINs, saved credential reuse, a Kotlin edit to “Swift seed” and a fresh replica reading the Mac’s completion.
2. Run [the connected test script](../scripts/android-interop.py) with the two host executables as described in the [README](../README.md). The legacy test requires **Update Todos-Mac**. The strict test enters a PIN, checks the Keystore record, receives the seed and verifies the Mac’s completion. Two more sessions use the Swift fixture’s local stdin controls to test bridge state, live revocation and marked HTTP rejection. Each revocation must survive an Android process restart.
3. Run the shared TLS tests for individual missing features, certificate mismatch, unmarked rejection, incorrect close reasons and competing endpoints. USB tests exercise the real Swift listener with a synthetic bridge and ephemeral identity. They cannot verify Bonjour routing, VPN access, EventKit or identity persistence across Mac restart.
4. **Before v1 release**, pair a physical Android device with the updated Mac. Verify both directions through Apple Reminders, recurring completion, Mac restart, Wi-Fi changes, Tailscale and port fallback. Cause a real bridge failure, check the simultaneous delivery and warning messages, then resolve it and observe recovery.
5. Revoke once while connected and once with the phone offline. Restart the Mac before the second reconnect. Both paths must stop retries and preserve unsent edits. Test sleep, generic rejection and denied network access separately. None should show revocation.
6. Add from both Android surfaces offline, force-stop, unlink the list on the Mac, and follow the [recovery checks](SCHEMA.md). Verify notification denial, screen-off delivery, reboot, clock and time-zone changes, single and grouped late alerts and both notification actions.
