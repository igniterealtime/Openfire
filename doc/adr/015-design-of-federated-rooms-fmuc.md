# ADR-015: Design of Federated Rooms (FMUC)

## Status

Accepted

## Context

Federated MUC (FMUC, XEP-0289) links a chat room on one server to a room on another, so that the occupants of both see one conversation. Openfire has had an implementation since 4.6.0, off by default (`xmpp.muc.room.fmuc.enabled`). OF-3491 reworks it: the earlier implementation did not relay status changes, discarded the history a joined room sent, stopped working after either server restarted, lost what was said while the servers could not reach each other, accepted a join from any room, and let a joined room post under any name.

The rework follows a protocol profile, [`doc/plans/2026-11-28-fmuc-federated-muc-rework.md`](../plans/2026-11-28-fmuc-federated-muc-rework.md): XEP-0289 version 0.2.1, a small set of additions that make repair after a failure possible, and a decision for each point the XEP leaves open, written as numbered rules (R1 to R91). The profile's open questions record the defaults that users and administrators see. [`doc/plans/2026-12-11-fmuc-design.md`](../plans/2026-12-11-fmuc-design.md) describes the classes, the lifecycle, locking and settings. This ADR records the structural decisions behind both, and the options set aside, so that a later change (clustering, a new XEP revision, a change of transport) can see what each decision protects.

Forces:

- **The link.** XEP-0289 is written for links that are slow, lossy or interrupted. A join answer for a room of thirty occupants takes more than a minute at 2.4 kbit/s. A link can fail silently, with no error from the server-to-server layer.
- **The XEP has one way for state to flow.** At a join, the joined room sends its occupants, history and subject. It defines no rejoin, no message identity, and no way to tell what the other side missed.
- **Room objects are copied.** Openfire hands out copies of a `MUCRoom`, so state held in a room object is not seen by every copy. The earlier implementation kept an `FMUCHandler` per room object, and waited on futures inside `MUCRoom.joinRoom` while the room was locked, for up to five minutes in primary-replica mode.
- **Room locks.** Delivering a stanza to a room on the same server takes that room's lock, so sending under one room's lock can make two federated rooms wait for each other.
- **Stream Management** (XEP-0198) on server-to-server connections, where both servers enable it, resends what a broken connection did not deliver, and keeps an outgoing session for resumption for up to its detach timeout (two minutes by default).
- **Peers.** A peer room is on another server, under another administrator. A peer that follows only the published XEP should still be served.
- **Clustering.** FMUC is off by default and not yet supported in a cluster; the design should not make a later clustered implementation harder than necessary.

## Options Considered

Each decision area below lists the options that were weighed.

### 1. Where federation state lives, and how a room's events are serialised

**Option 1a: A handler per room object** (the earlier implementation). State lives in the `FMUCHandler` a room holds; calls wait on futures for the peer.

- ✅ No new parts
- ❌ Copies of a room do not share the state
- ❌ Waiting on the peer under the room lock stalls the room, and sending under it can deadlock two local rooms

**Option 1b: State shared across a cluster now.** Keep federation state in a clustered cache from the start.

- ✅ Ready for clustering
- ❌ Clustering needs decisions this change does not make: which node sends to a peer server, how order is kept across nodes, what a node leaving means for its federations

**Option 1c: One coordinator per service, state keyed by room address (chosen).** `FMUCServiceCoordinator` is the only way into FMUC for a service. It keeps one `FMUCState` per room in a store keyed by the room's bare address, holding serialisable values only. For each event it takes the room's lock, builds an `FMUCHandler` over the room and its state, and discards it after the call. `FMUCFederation` and `FMUCLinkSupervisor` perform no I/O and read no clock: they are given the time and return actions that the handler carries out. Handlers only queue stanzas; `FMUCTransmitter` writes them on a send thread of its own, after the room lock is released.

- ✅ Every copy of a room finds the same state
- ✅ Nothing is written to the network under a room lock, so rooms on one server cannot deadlock through FMUC
- ✅ The federation logic is tested with a controllable clock and no server
- ✅ A later clustered implementation can replace the store
- ❌ A handler is built for each call
- ❌ One more thread per service, and a lock order (room lock, then the `FMUCState` monitor, then one `FMUCPeerTransmit` monitor) that every entry point must follow

### 2. How a federation is repaired after a failure

**Option 2a: Hold and repeat.** Each side keeps what it sent until a probe confirms it, and sends it again after a failure. This was built during the rework and removed.

- ✅ A short failure is repaired without a join
- ❌ The heaviest state in the design
- ❌ Overlaps with Stream Management where both servers enable it
- ❌ Does not cover a restart of either server

**Option 2b: Rely on Stream Management alone.**

- ✅ No FMUC-specific repair
- ❌ Only where both servers enable it, and only for a break shorter than the detach timeout
- ❌ Nothing survives a restart

**Option 2c: The XEP's join, visibly.** At each failure remove the other side's occupants; on rejoin admit them again; send nothing back.

- ✅ Simplest, and within the published XEP
- ❌ Every short break is shown to every occupant as the other side leaving and returning
- ❌ What the joining side's users said while the federation was down never reaches the joined side

**Option 2d: Rejoin, applied by difference, with send-back (chosen).** After a failure the joining room joins again with a first-join marker and `<history since="..."/>`, where `since` is the latest `sync_stamp` received from the peer less one minute: the peer's own clock handed back, so no two clocks are compared. The marker makes the joined room reset its view of the joining room. Both sides apply the answer by difference. The joining room then sends back the messages the joined room missed: those it accepted since its last confirmed probe. The other side's occupants stay listed for the link timeout (ten seconds by default) and are then shown leaving (status code 333). A high-water mark kept for a room whose history is reloaded lets this work after a restart.

- ✅ One mechanism for every failure, a restart included
- ✅ Occupants see only real changes after a short break, and the messages they missed as delayed messages
- ✅ Messages cross in both directions
- ❌ Needs profile additions (the marker, `since` from the peer's own timestamp, message identity)
- ❌ Recovers only what the rooms' histories still hold (25 messages by default)
- ❌ A peer that follows only the published XEP answers a join only once, so it cannot be repaired

### 3. How a failure is detected

**Option 3a: Errors from the server-to-server layer only.**

- ✅ No extra traffic
- ❌ A silent failure is never found; the other side's occupants stay listed indefinitely, as they did before

**Option 3b: Probes with deadlines counted from the start of an exchange.**

- ✅ Simple to state
- ❌ On a slow link a join answer outlasts any fixed timeout; the join is given up and asked again, which starts the answer again

**Option 3c: Probes with deadlines counted from progress (chosen).** A probe is an XMPP Ping (XEP-0199) from the room's bare address to the peer room's, sent once the confirmation delay has passed after something was sent, after the probe interval of silence, and at once when a server-to-server session to the peer's server closes. The join and probe timeouts count from the last progress: a stanza from the peer room, or repair traffic moving on the link to the peer's server. A window ping from the peer's server moves a probe's timeout by one probe timeout at most, because it shows that the peer sends, not that the probe arrived. Errors returned by the server-to-server layer, and the end of the outgoing session while something is unconfirmed, are failures too. When a probe goes unanswered, the room closes the outgoing session to the peer's domain, so that the rejoin goes over a new connection rather than one whose TCP retransmissions have backed off.

- ✅ A silent failure is found within the probe timeout
- ✅ An exchange that keeps moving is never given up, however slow the link
- ❌ A quiet federation costs one ping every probe interval in each direction
- ❌ Closing a stalled connection closes it for all traffic on it, FMUC or not

### 4. How what a service sends to one peer server is scheduled

**Option 4a: Each stanza to the router as it is produced.**

- ✅ No scheduler
- ❌ The answers to several rooms joining at once fill a slow link for minutes, and every live message waits behind them
- ❌ Needs sending under the room lock, or another thread with no ordering

**Option 4b: All live traffic first, a room's own included.**

- ✅ Shortest wait for live messages
- ❌ A room's live message would overtake the catch-up it follows, so one sender's order is lost, and a probe could confirm a catch-up that has not crossed

**Option 4c: Per peer server, live traffic ahead of other rooms' repairs, in windows (chosen).** `FMUCPeerTransmit` keeps, for each peer server, a live queue and a lane for each pair of rooms with a repair under way (a join answer or a catch-up). Live traffic goes ahead of other rooms' repairs; a room's own live stanzas to a peer room wait behind that pair's repair, so one sender's order is kept. Repairs go one at a time, in the order they started. After a window of repair stanzas (eight by default, `xmpp.muc.room.fmuc.link.window-size`) the service pings the peer's service and sends no further repair stanza until the ping is answered or the probe timeout passes; an unanswered window ping is repeated once after a third of the probe timeout. A queue holds at most ten thousand stanzas by default (`xmpp.muc.room.fmuc.link.queue-bound`), and a stanza beyond that fails its federation, which a join repairs. When a federation is interrupted or ends, its unsent repairs are discarded. One send thread serves every peer server of the service, a bounded number of stanzas to each in turn.

- ✅ A live message waits behind at most about one window of other rooms' repairs
- ✅ One sender's messages arrive in the order sent, across a break and its repair
- ✅ The window pings are the progress that keeps a slow repair's deadlines from passing
- ❌ A room's live messages wait for its own repair to cross
- ❌ On a 2.4 kbit/s link a window of the default size leaves about 11 seconds of margin within the default probe timeout

### 5. How FMUC uses Stream Management

**Option 5a: Ignore it.**

- ✅ FMUC behaves the same with and without it
- ❌ A break that resumption would repair without loss, but longer than the probe and link timeouts, is shown as the other side leaving and returning
- ❌ After a probe fails, resumption would send what the stalled connection still holds again, which a peer that follows only the published XEP shows twice

**Option 5b: Hold the deadlines while a session can be resumed, without a bound.**

- ✅ Every break that resumption repairs is invisible
- ❌ A crashed peer is shown leaving only after the detach timeout (about two minutes by default), and a peer that restarts within it is never shown leaving

**Option 5c: Same behaviour by default, a bounded hold, and an abandoned stream after a failed probe (chosen).** By default FMUC's deadlines run as without Stream Management. The resumption hold (`xmpp.muc.room.fmuc.link.resumption-hold`, 0 by default) lets an administrator hold the deadlines while the outgoing session can be resumed, for at most that time. When a probe goes unanswered, the room abandons the stream before closing the connection, so the session is not resumed and nothing unacknowledged is sent again. A stanza that Stream Management gives up on is a failure of the federation: it comes back as an error that names this server in its `by` attribute, or, for a presence, is reported to the service through a dropped-stanza listener. These need changes to `RequestingStreamManager` (`abandon`, the error marking, `DroppedStanzaListener`).

- ✅ A stopped or crashed peer is found out as quickly as without Stream Management
- ✅ An administrator can trade that speed for riding out short breaks, per peer server
- ✅ No message is shown twice because of a resend after a failed probe
- ❌ Changes outside FMUC that apply to every server-to-server session with Stream Management
- ❌ With the hold at its default, a break that resumption would repair is still repaired by a join

### 6. How a message is recognised when it arrives more than once

A message can arrive live, in a join answer's history, and in a send-back, so each room must recognise one it already holds.

**Option 6a: `<stanza-id/>` (XEP-0359) alone.**

- ✅ No new attribute
- ❌ Stanza ids can be switched off, a message can carry several, and each room assigns its own

**Option 6b: Content only** (author's nickname, `id` attribute and body).

- ✅ Works with any peer and with messages stored before this change
- ❌ Fails when a peer names the author by another address, or two messages have the same text and no `id`

**Option 6c: Remember every identity.**

- ✅ No message is ever delivered twice
- ❌ Unbounded memory, or a schema change to store identities

**Option 6d: `origin_id`, a bounded memory and a cut-off (chosen).** The room that first accepts a message gives it an identity, carried as the `origin_id` attribute of the `fmuc` element and never changed. A room recognises a message by its `origin_id` or by nickname, `id` and body together. It remembers both keys for the last messages it accepted (1000 by default, `xmpp.muc.room.fmuc.remembered-messages`, or as many as the room's history keeps when more), rebuilt from its history when needed; past that it keeps one time, the latest original time of a message it may have delivered and no longer recognises, and drops any history message no later than that.

- ✅ A message is shown once however it arrives, within the memory and the cut-off
- ✅ Bounded memory, no schema change
- ❌ A new attribute in the profile
- ❌ A genuine history message older than the cut-off, never held here, is not taken

### 7. What a permitted peer is trusted with

**Option 7a: The XEP's trust model.** Accept what a federated room states: authors, history, roles.

- ✅ The simplest, and the XEP's model
- ❌ A peer can post under the name of a local user, and an announced role can give local powers (as the earlier implementation allowed)

**Option 7b: Each room governs only its own users.** No kicks across a federation; announced roles ignored.

- ✅ Smallest trust in the peer
- ❌ Departs from the XEP's SHOULD on kicks; under default room settings most remote users could not change the subject

**Option 7c: A permitted peer speaks for its own occupants only (chosen).** A room accepts a join only from a room on its permitted list. A peer speaks only for occupants it announced, and cannot announce a user whose address is on a domain this server hosts. History that names a present occupant, a member's reserved nickname or a user of this server is refused. An announced role decides whether a remote occupant's message in a moderated room, or subject change, is accepted, and gives no power in the local room. A kick announced by a peer is carried out when its actor is a moderator there, never of a local owner or admin, and can be switched off per service, peer server and room. A local moderator's kick of a remote occupant is relayed to the occupant's node, which decides; the occupant leaves only when that node reports the session's leave. An occupant is one session on one route into the room, and a nickname is held on one route only, so a node cannot take the nickname, or speak as the moderator, of a user who joined directly.

- ✅ A peer cannot put words in the mouth of anyone present here, or act with local powers
- ❌ The peer still learns the real addresses of the room's occupants, even in a semi-anonymous room, can remove a local occupant other than an owner or admin by a kick, can attribute history to the nickname of a local user who has left and holds no reservation, and, unless a limit is set, can announce any number of occupants: the administrators of the two servers set up their rooms between themselves
- ❌ An unset permitted list permits no room, which is incompatible for existing federated rooms under ADR-011

## Decision

We will build FMUC as follows; the profile states each as rules, and the design document names the classes.

1. **State and serialisation**: option 1c. One `FMUCServiceCoordinator` per group chat service, one `FMUCState` per room keyed by its bare address, a handler built per call under the room's lock, and nothing written to the network under that lock.
2. **Repair**: option 2d. A rejoin with a first-join marker and a history request from the peer's own timestamp, applied by difference on both sides, followed by a send-back of what the peer missed; the other side stays listed for the link timeout.
3. **Detection**: option 3c. Probes, with the join and probe timeouts counted from progress, and a stalled outgoing connection closed after an unanswered probe.
4. **Scheduling**: option 4c. One scheduler per peer server, live traffic ahead of other rooms' repairs, repairs one at a time in windows confirmed by a ping, one sender's order kept, and a bounded queue.
5. **Stream Management**: option 5c. FMUC behaves the same by default; the resumption hold (default 0) bounds how long deadlines wait for a resumption; a failed probe abandons the stream before the close.
6. **Message identity**: option 6d. `origin_id`, a memory of messages (1000 by default), and a cut-off time.
7. **Trust**: option 7c. A permitted peer speaks for its own occupants only.

Primary-replica mode is removed from the code (the enum constant `FMUCMode.MasterSlave` stays), and FMUC stays off while clustering is enabled in the configuration or started; a node that joins a cluster ends its federations before its rooms are merged into the cluster's copies.

## Rationale

The link sets most of these decisions. On a slow or interrupted link, a repair that depends on a fixed timeout, or that asks again from the start, may never complete; deadlines counted from progress and repairs in windows let an exchange that moves finish, and let live traffic through meanwhile. A rejoin is the one exchange the XEP already defines, so building every repair on it, a restart included, gives one mechanism to test, at the cost of profile additions that a peer following only the published XEP ignores.

Keeping state apart from the room object, and keeping the network out of the room lock, follow from how Openfire handles rooms: copies, and locks that delivering to a local room takes. Keeping the federation logic free of I/O and clocks makes the timing rules testable without servers, which matters for rules that mostly concern what happens after seconds or minutes of silence.

Stream Management is used where it helps and bounded where it hides failures. A hold of zero keeps the detection of a crashed peer as fast as without it; abandoning the stream after a failed probe keeps a message from being shown twice. Message identity is needed because the rejoin and send-back deliberately send what may already have arrived; the memory and cut-off bound its cost.

The trust decision keeps the XEP's model of federated rooms cooperating (kicks, announced roles for voice and the subject) while refusing the claims that would let a peer impersonate a user of this server.

## Consequences

### What Becomes Easier

- Two federated rooms show one conversation, and recover from a break, a silent failure or a restart of either server without administrator action
- The federation logic is tested without a server, with a controllable clock
- A later clustered implementation has one store to replace, and serialisable state to share

### What Becomes Harder

- FMUC has more parts (coordinator, ticker, transmitter, session listener), a send thread per service, and a lock order to keep
- Stanza order towards a peer room is kept only because all of a service's FMUC traffic goes through one scheduler per peer server; any new sender must go through it
- The changes to `RequestingStreamManager` apply to every server-to-server session with Stream Management, FMUC or not
- Closing a stalled connection after a failed probe also breaks other traffic on that connection

### Constraints

- FMUC stays off by default and is not yet supported in a cluster. A clustered implementation must decide which node sends to a peer server, how order is kept across nodes, and what a node leaving means for its federations
- A peer that follows only the published XEP is served, but cannot be repaired after a failure
- Not recovered: messages older than a room's history holds, messages without a body, what a crashed server had accepted and not yet sent, and a subject set on the joining side while the federation was down
- The window size and queue bound are settings (`xmpp.muc.room.fmuc.link.window-size`, `xmpp.muc.room.fmuc.link.queue-bound`); a link much slower than 2.4 kbit/s needs a longer probe timeout
- The unset permitted list, and the API changes listed in the profile, need agreement under ADR-011 and ADR-010

### Left Open

Where the profile and the design document live is for the maintainers to decide. The options:

- **Keep them in `doc/plans/` on the main branch.** The FMUC code refers to the profile's rule numbers, which then stay resolvable; plans are not immutable, so they can drift from the code or be updated with it.
- **Turn the profile into an ADR, or a set of ADRs.** Its rules become immutable records, changed only by superseding; the profile is long, and much of it is behaviour rather than architecture.
- **Keep them off the main branch** (in the pull request, or the Jira ticket). The main branch carries only this ADR and the code; the rule numbers in the code then point to a document that is not in the repository, and would need to be removed or replaced by the plain-word explanations that shared classes already give.

The profile's own open questions, about the defaults that users and administrators see, are also left to the maintainers.

## References

- **OF-3491**: FMUC: make federated rooms consistent, recover after an interruption, and limit what a linked room may do
- **OF-2922**: the additions to XEP-0289 that this design adopts
- **OF-3481**: Server session listeners are not told when a server-to-server session closes
- **ADR-010**: Compatibility of Public Methods for Plugins
- **ADR-011**: Backwards Compatibility With Older Versions of Openfire
- **ADR-013**: Routing While a Broken Outgoing Server Session Waits to Be Resumed
- **XEP-0289**: Federated MUC for Constrained Environments, version 0.2.1
- **XEP-0198**: Stream Management
- **XEP-0199**: XMPP Ping
- [Protocol profile](../plans/2026-11-28-fmuc-federated-muc-rework.md), [design document](../plans/2026-12-11-fmuc-design.md), [FMUC map](../plans/2026-12-11-fmuc-map.md)
