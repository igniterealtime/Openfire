# Federated MUC (XEP-0289): design

This document describes how Openfire implements Federated MUC (XEP-0289): the parts, what each owns, and how they work together. It is for a developer or reviewer who knows XMPP and Multi-User Chat but not this code. The rules the implementation follows (R1 to R91) are in the [protocol profile](2026-11-28-fmuc-federated-muc-rework.md); the decisions behind the structure, and the options set aside, are in [ADR-015](../adr/015-design-of-federated-rooms-fmuc.md). This document explains how; the ADR records why. To read first, at a gentler pace, see the [FMUC map](2026-12-11-fmuc-map.md).

## 1. Overview

FMUC links a chat room on one server to a room on another, so that the occupants of both see one conversation. Each room that takes part is a node. The room that asks to federate is the joining side; the room it asks is the joined side. A room joins at most one other room (its outbound peer, set by an administrator) and may be joined by any number of rooms on its permitted list, so federations form a tree, and a room in the middle of a chain is the joined side of one federation and the joining side of another.

The joining side asks to join when its first local user arrives. The request is that user's presence, sent to the peer room with an `fmuc` payload. The joined side answers with its occupants, its history and its subject, and from then on each room relays what its own occupants do (joins, presence changes, messages, subject changes, leaves) to the other. A user who joins either room is admitted at once, whatever the state of the federation.

The design is built for a slow or unreliable link, which is what the XEP is written for. A failed federation is detected by a probe (an XMPP Ping) and repaired by joining again and asking for the history since the last timestamp received; both sides apply what they receive by difference, so occupants see only real changes.

FMUC is off by default (`xmpp.muc.room.fmuc.enabled`). With it off for the server or for a room, the room sends no FMUC stanza, starts no timer, keeps no federation state, and behaves as any other room.

Scope:

- Openfire to Openfire, using XEP-0289 version 0.2.1 in its published namespace with the profile's additions. A peer that implements only the published XEP can ignore every addition and is still served, but cannot be repaired after a failure.
- Not yet supported in a cluster: while clustering is enabled in the configuration or started, every room behaves as with FMUC switched off, and a federation that exists when clustering takes effect is ended (R81).
- Primary-primary mode only. A room whose stored outbound mode is primary-replica (`FMUCMode.MasterSlave`) does not federate, and the admin console says why.

The parts, by the plain names used in the [FMUC map](2026-12-11-fmuc-map.md) (each box), and the classes in each:

```mermaid
flowchart LR
    subgraph Room
        MUCRoom
        MUCOccupant
        MUCRoomFMUCAdapter
    end
    subgraph Coordinator
        FMUCServiceCoordinator
        FederationServerSessionListener
    end
    subgraph Handler
        FMUCHandler
        FMUCSynchroniser
        FMUCPeerPolicy
        FMUCMessageIdentity
        FMUCPrivateMessages
        FMUCStanzas
    end
    subgraph Record["Federation record"]
        FMUCFederation
        FMUCLinkSupervisor
        FMUCStateStore
        FMUCHighWaterMarkStore
    end
    subgraph Ticker
        FMUCTicker
    end
    subgraph Sender
        FMUCTransmitter
        FMUCPeerTransmit
    end
    Room -->|"local events"| Coordinator
    Coordinator -->|"one event"| Handler
    Ticker -->|"deadline due"| Handler
    Handler -->|"reads, updates"| Record
    Handler -->|"remote people, messages"| Room
    Handler -->|"stanzas to send"| Sender
```

Settings (`FMUCSettings`, `FMUCServiceSettings`) are read by the handler, the ticker and the sender, and are left out of the picture. Section 2 describes each class.

## 2. Components and responsibilities

FMUC's classes are in `org.jivesoftware.openfire.muc.spi`, except `MUCRoomFMUCAdapter` (in `org.jivesoftware.openfire.muc`, beside `MUCRoom`) and the admin pages.

```mermaid
flowchart TB
    subgraph Openfire["Group chat service"]
        Svc["MultiUserChatServiceImpl"]
        Room["MUCRoom"]
    end
    Admin["Admin pages"]
    Coord["FMUCServiceCoordinator (one per service)"]
    Store[("FMUCStateStore: FMUCState by room address")]
    Ticker["FMUCTicker"]
    Listener["FederationServerSessionListener"]
    Settings["FMUCServiceSettings"]
    Marks[("FMUCHighWaterMarkStore")]
    subgraph PerCall["Built for each call, for one room"]
        Handler["FMUCHandler"]
        Parts["FMUCSynchroniser, FMUCPeerPolicy, FMUCMessageIdentity, FMUCPrivateMessages"]
        Adapter["MUCRoomFMUCAdapter"]
    end
    Fed["FMUCFederation and FMUCLinkSupervisor (in FMUCState)"]
    TX["FMUCTransmitter (send thread per service)"]
    PT["FMUCPeerTransmit (one per peer server)"]
    Router["Packet router, server-to-server connections"]

    Svc -->|"FMUC stanzas, probe answers, errors, pings"| Coord
    Room -->|"join, propagate, roomDestroyed"| Coord
    Admin -->|"status, stop, apply settings"| Coord
    Admin --> Settings
    Coord --> Store
    Coord --> Ticker
    Coord --> Listener
    Coord -->|"handlerFor"| Handler
    Ticker -->|"tick"| Handler
    Listener -->|"serverSessionClosed"| Handler
    Handler --> Parts
    Handler --> Adapter
    Adapter --> Room
    Handler --> Fed
    Handler --> Marks
    Handler -->|"submit"| TX
    TX --> PT
    PT -->|"drain, on the send thread"| Router
```

### One per group chat service

**FMUCServiceCoordinator.** Each `MultiUserChatServiceImpl` creates one with itself, starts it when the service is initialised and stops it when the service shuts down. It owns everything that serves all rooms of the service (the state store, ticker, sender, session listener, settings and high-water mark store) and is the only way in. The service routes FMUC traffic to it (`processFmucStanza`, `routeAnswerOrError`, `answerPingFromRoom`); the room calls it (`join`, `propagate`, `roomDestroyed`); the admin console calls it (`getFederationStatus`, `getUnavailableReason`, `stopFederation`, `applyConfigurationChanges`). For each call it takes the room's lock, looks the room up, builds a handler (`handlerFor`), calls it, and makes the change visible (`syncChatRoom`) before releasing the lock. It listens for the stanzas that Stream Management drops unacknowledged without returning an error (`RequestingStreamManager.DroppedStanzaListener`), and hands a presence that one of its rooms sent to a peer room to that room's handler, on a `TaskEngine` thread (`stanzaDropped`). It also tells every room when FMUC is switched on or off (`fmucSwitched`) when this node is joining a cluster (`joiningCluster`, called before the service merges this node's rooms into the cluster's copies, and changing only this node's copies) or has left one (`clusteringChanged`), and when `clustering.enabled` is set or removed without a cluster event following (a property listener; a room is put back into the room cache only while clustering is not started). Whether clustering keeps the rooms from federating is one predicate, `isClusteringConfiguredOrStarted` (`ClusterManager#isClusteringEnabled` or `ClusterManager#isClusteringStarted`), which a room reads through `FMUCRoom` and `processStanzaWithoutFmuc` reads directly.

**FMUCStateStore** (`InMemoryFMUCStateStore`). One `FMUCState` per room, keyed by the room's bare address. State is kept apart from the room object because Openfire hands out copies of a room, and every copy must find the same state. A room has state only while FMUC is on for the server and the room; the coordinator removes it (`forget`) when the room is destroyed, removed from memory, or switched off.

**FMUCState.** Everything FMUC remembers for one room: the federation with its outbound peer, the federations with rooms that joined it, the answer to a join request being assembled (`FMUCState.PendingAnswer`), and the identities of the last messages it accepted (as many as `xmpp.muc.room.fmuc.remembered-messages` sets, or the room's history keeps when more), with the latest original time of a message it may have delivered and no longer recognises: the time it accepted the newest message its memory has forgotten, plus `xmpp.muc.room.fmuc.max-clock-ahead`, because a peer dates history by its own clock (R28). It holds serialisable values only. Remote occupants are not here: they are ordinary `MUCOccupant` entries in the room, each recording the node it is known through (`getFmucNode`, `isRemoteFmuc`). Beside it, **FMUCRoomLocalState** holds what matters to this server only (when a stray end notice was last sent, two warnings, the high-water mark last written).

**FMUCTicker.** One repeating `TaskEngine` task per service, once a second, scheduled only while some room has a deadline. Rooms register and deregister as their deadlines come and go; for each, the task takes the room's lock and calls `FMUCHandler.tick`. A room registers with the domains of its peer rooms, so that the rooms that an event of one peer server concerns are found without taking any room's lock (`roomsWithPeerOn`). After the service shuts down no task is scheduled until the service starts again; a room that registers meanwhile is kept.

**FMUCTransmitter** and **FMUCPeerTransmit.** The transmitter sends every FMUC stanza of the service. It keeps one `FMUCPeerTransmit` scheduler per peer server while something waits for that server, and writes what they release on a thread of its own (`fmuc-send-` and the service name). Each scheduler keeps a room's order towards a peer room, puts live traffic ahead of other rooms' repairs, paces repairs in windows confirmed by a ping, bounds its queue, and discards the unsent repairs between two rooms when their federation is interrupted or ends, or the room asks to join (`discardRepairs`) (section 4.3). The transmitter writes to the peer servers in turn, at most `BATCH` stanzas to each, so that a server for which stanzas keep arriving does not delay the others. It also records when repair traffic last moved on the link to each peer server, which the deadlines use: when the peer's server confirmed a window (`windowConfirmedAt`) and when it sent a window ping of its own (`windowPingAt`), and only for a domain on which a room of the service has a federation. After `shutdown` it writes nothing and creates no thread until `start`: a stanza handed over meanwhile waits, within the bound of its queue.

**FederationServerSessionListener.** Hears every server-to-server session that Openfire announces as created, and each that it reports as destroyed (once, whichever way it ends, also a session that Stream Management kept and could not resume). It registers a close listener on the connection of each, so that a connection that closes under a session kept for resumption is seen too. When a session ends or its connection closes, each Federated room with a peer on that domain probes at once instead of waiting for the probe interval. It asks the ticker which rooms have a peer on a domain that the session served, and takes the lock of those rooms only: a session of a domain that no room is federated with is ignored on the thread that reports it, with no lock taken, no handler built and nothing handed to the `TaskEngine`. It tells the rooms which of the two happened: when an outgoing session that carried the service's stanzas ends, a room with something unconfirmed is interrupted instead, because those stanzas may be lost with the session, whereas a connection that closes may be replaced by Stream Management, which then delivers what the session holds. It also keeps the outgoing sessions it was told of, and those that already exist when it starts (a service can be created again while the server runs), and reports the state of the one that carries the service's stanzas to a peer server (`outgoingSessionTo`: attached, detached and resumable, detached past its detach timeout, or none), which each room reads on every tick (R90). When a room's probe goes unanswered, it closes the outgoing session to that peer's domain if the session has a connection (`closeStalledOutgoingSession`, R91), abandoning its stream first where Stream Management is enabled, so that the session is not resumed and what the peer did not acknowledge is not sent again, once however many rooms' probes went over it, and tells the rooms of the close as such, with the time at which the session was closed (not the earlier time at which the close was asked for, as what a room sends in between is still written to the stalled connection): a room with something unconfirmed that it sent by then is interrupted, and a room with nothing unconfirmed whose probe went over the closed connection sends a new probe at once. The close runs on the `TaskEngine`, after the room that asked for it has released its lock. If the connection broke in between and Stream Management detached the session, there is no connection to close and the abandoned stream cannot be resumed, so the listener ends the session at once (`SessionManager.terminateDetached`) rather than leaving it to hold stanzas until its detach timeout; the same is done when a close listener that was already running detaches the session after the close. Once the service has shut down the listener closes nothing.

**FMUCServiceSettings** and **FMUCHighWaterMarkStore** hold the service's settings (section 6) and each room's high-water mark (section 7).

### Built for each call, for one room

**FMUCHandler.** Built over the room and its state, and discarded after the call. It classifies each stanza another node sends, applies the profile's rules and drives the room's federations. Entry points: `process`, `processProbeAnswer`, `processPeerError`, `probeReceived`, `serverSessionClosed`, `tick`, `join`, `propagate`, `applyConfigurationChanges`, `stop`, `stopOutbound` and `stopInbound`. Each holds the monitor of the room's `FMUCState`, because handlers share only that state. After each event, `afterChange` updates the room's registration with the ticker and writes the high-water mark when the outbound federation changed phase. The handler delegates to four parts built with it:

- **FMUCSynchroniser**: everything a join moves. On the joining side the request (`sendJoinRequest`), the answer assembled from what arrives (`processDuringJoin`), its application by difference (`applyAnswer`) and the catch-up; on the joined side the answer (`acceptJoin`) and the reset for a node that joins again (`reset`).
- **FMUCPeerPolicy**: which rooms may join (`refusalReason`) and what a peer may claim, such as history naming a user present here, a member's reserved nickname or a user of this server, which is refused (`historyRefusal`) or a time too far ahead (`isTooFarAhead`). It changes nothing and sends nothing.
- **FMUCMessageIdentity**: gives a local message the identity that travels as `origin_id` (`identifyLocalMessage`), recognises a message already held, selects history for an answer (`historyFor`), and merges and passes on history from a node (`acceptHistory`).
- **FMUCPrivateMessages**: private messages that cross a federation.

**FMUCFederation**, with its **FMUCLinkSupervisor**, is one relationship between the room and one other room: the room's role (`Role.JOINING` or `Role.JOINED`), the phase (section 3), retries, and the latest timestamp received from the peer. It performs no I/O and reads no clock: each method is given the time and returns `Action` values (`SendProbe`, `RetryJoin`, `JoinTimedOut`, `Interrupted`, `Lost`, `Send`), which the handler carries out. The supervisor keeps the deadlines. The join timeout and the probe timeout count from the last progress: a stanza from the peer room, or repair traffic moving on the link to the peer's server. The link deadline, which bounds how long the peer's occupants stay listed after a failure, counts from the failure.

**MUCRoomFMUCAdapter** (implementing `FMUCRoom`) performs FMUC's operations on a `MUCRoom`: admitting, updating, renaming and removing remote occupants, delivering federated messages, applying a federated subject, and reading and merging history. Those operations are not public methods of the room, so the adapter sits in the room's package. It is built only through `MUCRoomFMUCAdapter.of(MUCRoom, FMUCRoom.Access)`, whose key only the FMUC package holds, so code elsewhere cannot perform them. Tests implement `FMUCRoom` with a fake room.

**FMUCStanzas** is the wire format: a builder for each stanza one node sends another (`joinRequest`, `reject`, `endNotice`, `leave`, `probe`) and a parser (`parse`) that classifies a received stanza or marks it malformed. It holds no state. **FMUCCause** is the reason for a change of state: one kind from an enumeration with its details, serialisable with the rest of the federation state. The admin console shows it from the key of its kind with the details as parameters, and the log states it in English, and **FMUCDropLog** limits WARN lines for dropped stanzas to one a minute per sending domain.

### In the room, the service and the admin console

`MUCRoom` holds its FMUC configuration (`isFmucEnabled`, `getFmucOutboundNode`, `getFmucOutboundMode`, `getFmucInboundNodes`) and its occupants, remote ones included, and no federation state. It calls the coordinator from `joinRoom`, `broadcastPresence` and `broadcast` (through `propagateThroughFmuc`), `sendPrivatePacket` and `destroyRoom`. Its broadcast skips remote occupants, who are reached through their own node. A local occupant that a kick, a ban or an affiliation change removes is announced to the federated rooms as that occupant's own leave, at the point where it is removed, once for each session.

**Occupants.** An occupant is one session on one route into the room: it joined directly, or it is known through one node (`getFmucNode`). A user can therefore be several occupants: several sessions, which share a nickname, and both directly and through a node. A nickname is held by one user on one route (R24): a join or a change of nickname is refused with a conflict when an occupant on another route holds it, whatever its address, and `FMUCHandler.admit` applies the same check to what a node announces (`holdsNicknameAgainst`). A full address alone names the occupant that joined directly when there is one (`MUCRoom.getOccupantByFullJID`, `findNickname`), so the sender of a stanza that reaches the room directly, and the actor of a moderator's request, is that occupant; what a node sends is matched only to the occupants known through that node. A rename is sent to the other nodes for each session under the old nickname, a private message is delivered to every session of its nickname and sent to a node once (R30), and the idle checks recognise a remote occupant by nickname as well as address.

**Addresses withheld.** A node decides whether its occupant's real address may be shown (R38); `MUCOccupant.isFmucAddressWithheld` records that it was withheld. The room then shows it to nobody: the admin console's occupants and room cache pages show "withheld" in its place, an affiliation change that names such an occupant by nickname is refused (`IQAdminHandler`), and an affiliation list does not tie an address to its nickname or role. When the room's `muc#roomconfig_whois` changes, `IQOwnerHandler` calls `FMUCServiceCoordinator.disclosureChanged`, and the handler sends each local occupant's presence to every federated node again under the new rule.

`MultiUserChatServiceImpl` hands the coordinator every stanza with an `fmuc` element, every probe answer and error stanza (before ordinary processing), and every ping to a room's bare address; tells it when a room is loaded (`roomLoaded`) or leaves memory (`forget`); calls `joiningCluster` from `joinedCluster` before it restores the cache, and `clusteringChanged` from `leftCluster`; and asks `isKnownThroughFmucNode` so that its idle checks leave remote occupants alone.

The room's Federation page (`MUCRoomFederationServlet`, rendered by `muc-room-federation-page.jsp`) sets federation on or off, the outbound peer, the permitted rooms (validated by `RoomFederationForm`) and the room's own setting for kicks from federated rooms, shows each federation as a `FederationStatus`, and can stop one. It saves the settings whole: the kick setting is stored only after the room is applied and stored, and when that fails the room's previous settings are put back, applied and stored. A form that is not saved is shown again as entered. It shows the warnings of `FMUCConfigurationCheck` (no room to join and none permitted, primary-replica mode, federation off for a room with peers), each saying what to change, and notes that the room's maximum counts only the occupants who join on this server. The service's federation settings page (`MUCServiceFederationServlet`) edits the timing defaults, the per-peer overrides (timings and kicks), the service's kick default and the presence-stripping list. It checks the retry intervals of each form against the values in effect where the form sets none: a peer's form against the service's defaults and the system properties, the service's form against the system properties and every peer that overrides a retry interval. The confirmations of both pages read their text from an HTML-escaped data attribute, so no translation can break their script.

A kick crosses a federation in both directions. `FMUCHandler.kickAnnounced` handles an unavailable presence with status 307 for an occupant that the room does not know through the sending node. It finds the target by address and nickname; for a local occupant it carries out the kick (`FMUCRoom.kickLocalOccupant`) when the actor is an occupant known through that node as a moderator and the settings allow it, never for a local owner or admin (the affiliation a node announces for its actor cannot be checked here), and tells the user when it does not (`FMUCRoom.tellOfRemoteKick`). For an occupant of a third node it passes the kick to that node and remembers it until the link timeout (`FMUCRoomLocalState.passedKicks`), so that the third node's refusal is returned to the node that sent the kick (`relayedKickRefused`, then `refuseKick`); it refuses at once a kick that it cannot pass on, or whose target no longer has the address and nickname the kick names.

A local moderator's kick of a remote occupant goes through `MUCRoom.kickOccupant` (a full or bare address) or `MUCRoom.kickRemoteOccupants` (the occupants under a nickname, which `IQAdminHandler` resolves), then `relayKickThroughFmuc`, which refuses the whole request with `NotAllowedException` before anything is sent unless the kick is a moderator's (status 307, by an occupant that joined directly), no target has a higher affiliation, and every target can be reached (`FMUCServiceCoordinator.canRelayKick`). A moderator's kick by bare address of a user who is also present directly relays the kicks first and removes the direct sessions only when that succeeds; a kick that the server makes itself, with no actor, removes the direct sessions only. `FMUCServiceCoordinator.kickRemoteOccupant` sends one kick for each session, with an id that starts `fmuc-kick-`, and records it in `FMUCRoomLocalState.pendingKicks` by node and real address. The occupant stays until its node announces that session's leave (`FMUCHandler.occupantLeft`, which shows a leave announced as a kick with status 307), so that the two rooms never disagree. Only that leave confirms the kick: the leave of another user under the old nickname, or of another session of the same user, does not. A refusal from the node (an error presence with the kick's id) or the link timeout passing on the ticker (`FMUCHandler.expireRelayedKicks`) has the moderator told, once for each kicked occupant, in a message from the room (`FMUCRoom.tellOfKickNotCarriedOut`). The moderator's request waits too: `IQAdminHandler` hands the room an `FMUCKickAnswer`, which each relayed kick of the request waits on, and releases it once it has handled every item. The answer is sent with success when every kicked session has left, and with `not-allowed` as soon as one kick is refused or passes the link timeout, when a session is removed without its node announcing the leave, or when the room is destroyed, forgotten or stops federating, clustering included (`FMUCRoomLocalState.abandonKicks`), as XEP-0045 section 8.2 informs the moderator after the removal. A room that does not carry out a kick announced to it, for its settings, the affiliations or a local owner or admin as its target, refuses it to the node (`FMUCHandler.refuseKick`), but only when the kick's id has the prefix `fmuc-kick-` that Openfire gives a relayed kick, so a node that does not expect a refusal never receives one.

Collisions (R24, R25, R80) are handled by `FMUCHandler.admit` and `FMUCHandler.collisionReceived`. `admit` refuses an announced occupant whose nickname is held by an occupant known locally or through another node, whatever its address, or through the same node by another bare address, so a node shares a nickname only with its own occupant's other sessions; a rename from a node is checked the same way. A collision for a local occupant removes it only while its announcement to that node is open: each `FMUCFederation` records the local occupants announced to its peer (`FMUCHandler.noteAnnouncement`, on every available presence of a local occupant that `sendVia` sends, and `FMUCSynchroniser` for the join request), with a deadline of the join timeout for a live announcement and the link timeout for one sent in a paced repair; the request's occupant gets the join timeout again when the join completes. The record is cleared when the peer starts to build its view of the room again (a new join request, or the peer joining again), an update under the same nickname opens nothing, and a leave or a change of nickname ends it.

## 3. Federation lifecycle

The phases are those of `FMUCFederation.Phase`. The joining side uses Not federated, Joining, Federated and Waiting; the joined side keeps one federation for each room that joins it, in Not federated, Federated or Interrupted.

```mermaid
stateDiagram-v2
    state "Joining side" as JoiningSide {
        state "Not federated" as J_NF
        state "Joining" as J_JOINING
        state "Federated" as J_FED
        state "Waiting" as J_WAIT
        [*] --> J_NF
        J_NF --> J_JOINING : first contributed occupant
        J_JOINING --> J_FED : subject completes the answer
        J_JOINING --> J_WAIT : refusal, delivery error, join timeout, answer too large
        J_FED --> J_WAIT : failure, end notice, administrator stop
        J_WAIT --> J_JOINING : retry with peer heard from, or answer resumes
        J_WAIT --> J_WAIT : retry with link silent, probe sent
        J_FED --> J_NF : last contributed occupant leaves
        J_WAIT --> J_NF : last contributed occupant leaves
        J_JOINING --> J_NF : switched off, peer changed, room destroyed
    }
    state "Joined side, per joining room" as JoinedSide {
        state "Not federated" as D_NF
        state "Federated" as D_FED
        state "Interrupted" as D_INT
        [*] --> D_NF
        D_NF --> D_FED : request from a permitted room, answer sent
        D_FED --> D_FED : request again, reset by difference
        D_FED --> D_INT : failure
        D_INT --> D_FED : request, reset by difference
        D_INT --> D_NF : link timeout, or end notice
        D_FED --> D_NF : end notice, last occupant leaves, stop, not permitted
    }
```

What moves a federation:

- **Starting.** `FMUCSynchroniser.considerJoining` sends a join request when a contributed occupant (one the room brings to the link: a local user, or in a chain an occupant known through another node) appears and the outbound federation is Not federated; `attemptOutbound` does the same when settings change. A room set to join a room that has already joined it first ends that inbound federation with an end notice (R2).
- **Completing.** The subject that completes the answer makes the joining side Federated (`FMUCFederation.joinCompleted`); `acceptJoin` creates the joined side's federation as Federated when it sends the answer.
- **Failing.** A failure (section 4.3) interrupts a Federated federation (`FMUCFederation.failure`): the joining side goes to Waiting with a retry scheduled, the joined side to Interrupted to wait to be joined. On both sides the peer's occupants stay listed until a join completes, a refusal arrives, or the link timeout passes.
- **Waiting.** A retry follows after `retry.initial`, doubling up to `retry.max`. If nothing has been heard from the peer since the failure, the retry is a probe and the join request follows its answer. A stalled answer is kept: if more of it arrives before the room asks again, the room returns to Joining without a new request (`FMUCSynchroniser.processWhileWaiting`).
- **Losing.** When the link timeout passes without a join completing, `tick` returns `Lost` and the peer's occupants are removed with status code 333. The joining side keeps retrying; the joined side forgets the federation.
- **Ending**: section 4.4.

## 4. Main flows

In the examples, room A on server A joins room B on server B.

### 4.1 Joining a remote room

1. A user joins room A. `MUCRoom.joinRoom` admits the user and calls `FMUCServiceCoordinator.join`, which reaches `FMUCSynchroniser.considerJoining`.
2. `sendJoinRequest` sends the user's own presence from their occupant address in A to the same nickname in B, with an `fmuc` element (`from` the user's real address, `initial="true"`, `sync_stamp`), a `<history/>` limit of what A keeps, and `since` when A has received timestamps from B before. The request has a fresh `id` (`fmuc-join-` and a UUID), recorded in the room's `PendingAnswer`. The federation becomes Joining.
3. On server B, `processFmucStanza` reaches B's handler; with no federation yet, `FMUCPeerPolicy.refusalReason` decides. A room that is not permitted gets a refusal. A permitted one reaches `FMUCSynchroniser.acceptJoin`, which creates the federation and sends the answer: first `supersedeAnswer` drops any unsent rest of an earlier answer to A, then one presence for each occupant not known through A, the requested history, and the subject from B's bare address carrying the request's `id`. These are repair traffic (`Traffic.JOIN_ANSWER`). Then the request's occupant is admitted.
4. On server A, `processDuringJoin` folds each stanza into the pending answer: a presence replaces what the answer holds for its author, a delayed message joins its history, and live messages and subject changes are held (at most `xmpp.muc.room.fmuc.join.max-held`, 100 by default) until the join completes. Each stanza of the answer is progress, so the join timeout counts from the last one; a stanza from B that is no part of the answer, such as B's own join request, is not. Any error from B's room while joining (a refusal such as `forbidden`) ends the attempt as a refusal does, and the Federation page names its condition. A delayed message is history only because no node passes a client's delay on: `FMUCHandler` removes every delayed-delivery element from a message or subject change that it passes on live (`FMUCStanzas.withoutDelay`), since a delayed subject would end B's answer early.
5. The subject completes the answer. If `FMUCStanzas.answersAnEarlierJoinRequest` finds the `id` of an earlier request, it completes nothing: what arrived since the latest request belongs to the earlier answer and is dropped. A subject with the latest `id`, or with none (a peer that follows only the published XEP), completes the join: `applyAnswer` admits or updates the answer's occupants, removes occupants known through B that it does not list, merges new history in time order (delivered as delayed messages), and adopts the subject, which it then passes on to its other federated nodes from its own bare address with the time it came with (`passOnRoomSubject`, R34). A node applies a subject change from a federated room's bare address under the usual ordering (R33) and passes it on, so a chain converges on one subject. History is ordered by the room's own delay stamp, the last one on each message, and a message with no stamp that is a time is not merged.
6. Room A then catches B up (`Traffic.CATCH_UP`): a leave for the request's occupant if they left meanwhile, the presence of every other contributed occupant, and the messages B missed since A last had confirmation from it. Held live traffic is handled last.

### 4.2 A live message crossing

1. A local user in A sends a groupchat message. `MUCRoom.broadcast` calls `propagateThroughFmuc` before its own broadcast, which reaches `FMUCHandler.propagate`.
2. `identifyLocalMessage` gives the message its identity (the room's stanza id, or a new UUID), carried as `origin_id` and never changed. A copy goes to each federated node except the one the sender is known through, from the sender's occupant address to the peer room's bare address.
3. `FMUCFederation.stanzaToSend` allows the send only while Federated; nothing is kept for later in any other phase, because a join repairs what was missed. `FMUCHandler.send` removes the listed presence extensions and hands the stanza to `FMUCTransmitter.submit` as live traffic.
4. On server B, the handler finds a Federated federation and handles it as live traffic (`processLiveTraffic`). The author must be an occupant known through A; a message B already holds (by `origin_id`, or by nickname, `id` and body) is dropped. A new one is delivered to B's local occupants from the author's occupant address without the `fmuc` element, stored with its identity, announced to plugins, and passed on to B's other federated nodes.
5. Once the confirmation delay has passed since the first stanza no probe covers, A's ticker sends a probe: a ping from A's bare address to B's, with an id beginning `fmuc-probe-`. Its answer reaches `processProbeAnswer`, and the time the probe was sent becomes the time A last had confirmation. A quiet federation sends one probe each probe interval.

### 4.3 A link failure detected and repaired

A failure is a probe unanswered for the probe timeout since the last progress; a stanza returned as `remote-server-not-found` or `remote-server-timeout` (and, for a presence or message, `service-unavailable` or `recipient-unavailable`); a stanza refused because the queue for that server is full; a stanza that Stream Management gave up on, which comes back as an error that names this server as the entity that generated it (the `by` attribute of the error, checked by `RequestingStreamManager.isErrorGeneratedBy`) or, for a presence, is dropped and reported to the service (`FMUCHandler.stanzaDropped`); or the end of the outgoing server-to-server session while something that the room sent is unconfirmed. A server-to-server session that closes otherwise makes each Federated room on that domain probe at once, and the probe decides. `FMUCFederation.serverSessionClosed` holds that rule: the federation remembers since when something is unconfirmed, and an outgoing session that ends interrupts it when that is the case, because the answer to a probe sent afterwards would arrive over a new connection and confirm what the old one lost. With Stream Management, an outgoing session whose connection breaks is detached and kept for resumption: what the room sends waits in it. By default the room's join, probe and link deadlines run as without Stream Management; with the resumption hold set (`xmpp.muc.room.fmuc.link.resumption-hold`, a timing setting with a service default and peer overrides), the room holds them while the session can be resumed, for at most the hold (`FMUCLinkSupervisor.outgoingSession`, R90). If the session is resumed, or the hold passes, the deadlines count from then; if it ends unresumed, the end is that of an outgoing session: a room with something unconfirmed is interrupted, and otherwise a probe that waited in the session is replaced by a new one sent at once. When a probe goes unanswered (which cannot happen while a hold is in effect), the room also closes the outgoing session to the peer's domain, if it has a connection, so that the rejoin goes over a new connection rather than one that TCP has stopped moving after an outage (R91); the joined room does the same, so its answer to the rejoin goes over a new connection too. Openfire opens the new session on demand, for FMUC and for any other traffic to that domain.

```mermaid
sequenceDiagram
    participant TA as FMUCTicker (server A)
    participant A as Room A handler (joining side)
    participant SA as Server A sender (FMUCTransmitter)
    participant B as Room B (joined side, server B)

    Note over A,B: Federated. The link fails without an error.
    TA->>A: tick: confirmation delay passed
    A->>SA: probe (live)
    SA--xB: ping is lost
    TA->>A: tick: probe timeout since last progress
    Note over A: Waiting. B's occupants stay listed until the link timeout.
    A->>SA: close the outgoing session to B's domain (R91)
    TA->>A: tick: retry due, link silent since the failure
    A->>SA: probe before joining
    SA->>B: ping
    B-->>A: result
    A->>SA: join request (new id, initial, history since the mark less a minute)
    SA->>B: join request
    Note over B: reset: occupants known through A await confirmation
    B->>A: answer window: occupants and history (8 stanzas)
    B->>SA: window ping from service B to service A (progress for A)
    SA-->>B: result (progress for B, next window released)
    B->>A: next window, then subject with the request's id
    Note over A: join completes, answer applied by difference
    A->>SA: catch-up (occupants, missed messages), then probe
    SA->>B: catch-up in windows, then probe
    Note over B: occupants not announced again are removed
```

1. **Detection.** `FMUCFederation.tick` finds the probe overdue and interrupts the federation. Nothing more is sent to the peer for it; local users go on talking, and their messages stay in A's history.
2. **Probe before rejoin.** When the retry is due and the peer has not been heard from since the failure, `tick` returns `SendProbe` rather than `RetryJoin`, because a join request repeated into a link that is slow rather than dead makes the peer start a large answer again. Anything from the peer clears the silence, and the room asks to join at once (`probeAnswered`, then `retryJoin`). A late answer to an earlier probe clears it too, unless it is an error that this server returns in the peer's name: `remote-server-not-found`, `remote-server-timeout`, `service-unavailable`, or any error that names this server as the entity that generated it, with which Stream Management returns a probe that it held when the session ends without being resumed, as after the R91 close (`FMUCHandler.processProbeAnswer`).
3. **Rejoin.** The request has a new `id`, the first-join marker, and `since` the latest timestamp received from B less one minute. That timestamp is B's own clock handed back, so no two clocks are compared. After a restart, a room whose history is reloaded takes it from its high-water mark.
4. **Reset on the joined side.** A request with the marker from a node that is Federated or Interrupted reaches `FMUCSynchroniser.reset`: the occupants B knows through A await confirmation, the federation is Federated again, and B sends a full answer, replacing any unsent earlier one. Occupants A announces again in its catch-up are kept; the rest are removed when A's first probe, message or subject change arrives, or when the confirmation deadline passes (`removeUnconfirmed`).
5. **Live traffic first, repairs paced.** A service's rooms federated with rooms of one other server share one server-to-server connection, and XMPP has no priority within a stream, so ordering happens before a stanza reaches the connection. `FMUCPeerTransmit` keeps a queue of live stanzas and a lane for each pair of local room and peer room with a repair under way, and takes live traffic first. A room's own live stanzas to a peer room with a repair waiting go behind that repair, to keep the room's order (this includes its probe, so the probe's answer confirms the catch-up). Repairs go one lane at a time, in the order they started. After a window of repair stanzas (`xmpp.muc.room.fmuc.link.window-size`, eight by default, read through `FMUCLimits`) the scheduler pings the peer's service from its own service address (id prefix `fmuc-window-`) and writes no more repair stanzas to that server until the ping is answered (`FMUCTransmitter.confirm`) or the probe timeout passes. A ping unanswered after a third of the probe timeout (`REPEAT_FRACTION`) is sent once more with an id of its own, and an answer to either releases the window: if the segment carrying the ping is lost, the repeat is the later data from whose acknowledgement TCP learns of the loss, rather than waiting out a retransmission timer that a queued window has stretched past the probe timeout (R82). A live stanza therefore waits behind at most about one window of repair traffic. A queue holds at most `xmpp.muc.room.fmuc.link.queue-bound` stanzas (ten thousand by default); a stanza beyond that fails its federation, which a join repairs. When a federation is interrupted or ends, and before a room asks to join, the handler has the unsent repairs between the two rooms discarded (`FMUCPeerTransmit.discardRepairs`), so that the probe and the join request that re-establish the federation, or the end notice, do not wait behind stanzas that the peer room would drop; live stanzas that waited behind them move to the live queue in their order.
6. **Window pings count as progress.** The answer to a window ping shows the sender that its repair is arriving; a window ping received from the peer (`windowPingReceived`) shows that the peer is sending a repair, behind which what this side awaits may be queued. Each federation counts its join and probe timeouts from the later of that and the last stanza from the peer room, so an answer that takes minutes to cross a narrow link is not given up while it moves. A window ping received from the peer moves a probe's timeout by one probe timeout at most: it does not show that the probe arrived, and a peer whose pings go unanswered keeps sending them.
7. **History both ways.** B sends its history since the requested time; A merges what it does not already hold and delivers it as delayed messages; a message no later than what A can still recognise (it has left A's full history or its memory of messages) is dropped, so it is not shown twice. A sends back what B missed (`FMUCSynchroniser.missedBy`, read before the answer's history is merged), and B drops any it already had. The latest timestamp that a rejoin asks from moves only for a presence, or for a message that the room delivered or already held: a message that it dropped leaves it where it was, so that the next join asks for that message again (R62). Times read from another node are cut to the millisecond that the room stores, so a stanza compares the same before and after it is stored. What B missed is what A accepted since the time last confirmed (`FMUCFederation.getLastConfirmed`), which on the joining side only an answered probe moves: the join that completes leaves it, so messages sent back that are lost to a further failure, or refused by a full queue, are sent back again by the next join.
8. **Too late.** If the link timeout passes first, each side removes the other's occupants with status code 333 and shows them again when a join completes.

A peer room that no longer exists answers a probe with `item-not-found`, which is read as an end notice (R78).

A peer room on a server without FMUC takes the join request for an ordinary join and answers with a self-presence, history and the subject, none of which carries `fmuc`. While joining, `FMUCHandler.processStanzaWithoutFmuc` (reached through `FMUCServiceCoordinator.processStanzaWithoutFmuc`, which checks the room's outbound peer before it locks the room) takes such a stanza as the sign: the room leaves with an unavailable presence (kept and sent again on the next tick or stanza from that peer when the sender refused it), removes the occupants still listed from an earlier federation with that room, warns once, records the cause, and `FMUCSynchroniser.sendJoinRequest` sends nothing to that peer until `applyConfigurationChanges` (R14).

### 4.4 Ending a federation

- **The last contributed occupant leaves A.** The leave is relayed as usual and `afterLeave` ends the outbound federation and removes B's occupants. When the last occupant known through A leaves B, B forgets the federation and sends an end notice.
- **On purpose.** An administrator's stop (`stopFederation`, which calls `stopOutbound` or `stopInbound`), federation switched off, a changed outbound peer, a room taken off the permitted list, or the room destroyed (`roomDestroyed`, then `FMUCHandler.stop`). The ending side removes the other side's occupants and tells the peer: a joining room sends a leave for each contributed occupant and then an end notice (`endOutbound`); a joined room sends an end notice (`endInbound`); `endAll` ends every federation of the room. A stopped outbound federation is retried while the room has users; to keep a room out, take it off the permitted list.
- **Receiving an end notice** (a presence from the peer room's bare address whose `fmuc` element holds `<left/>` or `<stop/>`; `endNoticeReceived`). The joined side removes the sender's occupants and forgets the federation. The joining side, if it still has users, keeps the peer's occupants listed and joins again, so a peer that only lost its state is rejoined without a visible change. End notices are not answered.
- **Stray traffic.** An FMUC stanza from a permitted room, or the outbound peer, with which there is no federation is answered with an end notice (at most once per initial retry interval for each room), so a node whose peer restarted learns that it has to join again.

## 5. Threading and locking

Three locks, always taken in this order:

1. **The room lock** (`MultiUserChatServiceImpl.getChatRoomLock`). Every entry into FMUC for a room holds it: the coordinator, ticker and session listener take it; the room's own calls are made by `MUCRoom` with it already held.
2. **The monitor of the room's FMUCState**, held by each handler entry point.
3. **The monitor of one FMUCPeerTransmit**, held briefly to queue a stanza or take the next one. It takes no other lock.

Threads:

- Stanzas from other servers arrive on whichever thread routes them to the service.
- The ticker runs on the `TaskEngine` once a second and visits registered rooms one at a time, each under its lock; a run that finds the last still in progress is skipped.
- A session close is seen on the connection's I/O thread, and a session's end on the thread that ends it; the listener returns at once and hands the work to the `TaskEngine`. Only rooms in memory with a deadline and a peer on a domain that the session served are visited; when there is none, nothing is handed over.
- The ticker reads the state of each peer's outgoing session (`FMUCServiceCoordinator.outgoingSessionTo`) while it holds a room's lock. That read takes no lock of the coordinator or of Openfire's session handling: it copies the listener's set of sessions and reads fields of each session.
- Sending happens on the service's send thread (`FMUCTransmitter.drainAll`): for each peer server, `FMUCPeerTransmit.drain` takes the next stanza under the scheduler's monitor, releases it, and writes the stanza through the packet router. One thread serves every peer server of the service; routing does not wait for the peer, so a slow peer does not hold up the others.

**Nothing is written to the network under the room lock.** A handler only queues: `FMUCTransmitter.submit` never writes. Writing to a room on the same server takes that room's lock, so writing under one room's lock could make two federated rooms wait for each other, or make a room process a stanza in the middle of sending its own. The `TaskEngine` is not used for sending because it runs a task its pool refuses on the caller's thread, which may hold a room lock. The coordinator routes its own answers (to a ping from a room, and for a missing room) after releasing the lock. One exception: with FMUC off for the room, an IQ request carrying an `fmuc` element is answered with `service-unavailable` directly, so that such a room never starts the send thread.

At shutdown, `FMUCServiceCoordinator.stop` has each room write its high-water mark, stops the listener and the ticker, and stops the sender: queued live stanzas (a leave, an end notice) are written within a few seconds, and repair stanzas still waiting for a window are dropped. Stopping one service does not affect another. After that, the sender and the ticker of the service do nothing until the service is started again: a stanza that a room hands over waits in its queue and starts no thread, a room that gets a deadline starts no task, and the listener closes no session.

## 6. Settings

**Server-wide** (dynamic system properties):

| Property | Default | Meaning |
|---|---|---|
| `xmpp.muc.room.fmuc.enabled` | false | FMUC on for the server |
| `xmpp.muc.room.fmuc.join.timeout` | 30 seconds | how long nothing may arrive of a join answer |
| `xmpp.muc.room.fmuc.retry.initial` | 5 seconds | first retry after a failure |
| `xmpp.muc.room.fmuc.retry.max` | 1 minute | longest retry interval |
| `xmpp.muc.room.fmuc.link.confirm-delay` | 5 seconds | how long after sending a probe follows |
| `xmpp.muc.room.fmuc.link.probe-interval` | 5 minutes | probe when nothing was received for this long |
| `xmpp.muc.room.fmuc.link.probe-timeout` | 30 seconds | unanswered probe, with no other progress, is a failure; also the longest wait for a window ping, which is repeated after a third of it |
| `xmpp.muc.room.fmuc.link.timeout` | 10 seconds | how long a peer's occupants stay listed after a failure or end notice |
| `xmpp.muc.room.fmuc.link.resumption-hold` | 0 (no hold) | with Stream Management, how long at most the deadlines wait while the outgoing session can be resumed (R90); the only setting that may be zero |

**Per service and per peer server.** On the service's federation settings page each timing setting can have a service default and an override for a peer domain. An override applies to that domain's group chat service and to those of its subdomains, so one for a server's domain covers its group chat services, and one for a group chat service's own domain wins over its server's for each setting it sets; a setting it leaves unset comes from the nearest parent domain that sets it. `FMUCServiceSettings.forPeer` resolves each setting as the peer override, else the service default, else the system property, within one second to one day. Settings are read each time a room needs them, so a change takes effect at once; what `forPeer` resolves from them is reused while the properties it read are unchanged. They are service properties: `fmuc.timing.<setting>` (whole seconds; `<setting>` is the property key without `xmpp.muc.room.fmuc.`, such as `link.probe-timeout`) and `fmuc.peer.<domain>` (`<setting>=<seconds>` pairs separated by commas).

**Presence stripping** (server-wide, `xmpp.muc.room.fmuc.relay.presence.strip`, empty by default, edited on each service's federation settings page and labelled there as server-wide): a list of presence extensions removed from every presence a federated room relays, stored with the multi-value property support of `JiveGlobals` (one value for each entry), so it has no limit on its length. A namespace removes every child element in it; `{namespace}name` removes only elements of that name. A deployment on a narrow link can use it to drop entity capabilities, avatar hashes and similar payload. MUC's own elements and FMUC's are never removed (`FMUCStanzas.NEVER_STRIPPED`); messages are not affected.

**Limits** (dynamic system properties, held by `FMUCLimits` and read where they are used, so a change takes effect at once). For a number 0 means no limit; for a duration a negative value does. The defaults are a judgement, not derived from measured capacity.

| Property | Default | Meaning |
|---|---|---|
| `xmpp.muc.room.fmuc.max-occupants-per-node` | 0 (no limit) | occupants admitted through one node, and presences a pending answer may hold (R79) |
| `xmpp.muc.room.fmuc.join.max-held` | 100 | live stanzas held while a join is in progress (R76) |
| `xmpp.muc.room.fmuc.join.max-history` | 1000 | history asked for by a room that keeps all its history (R7) |
| `xmpp.muc.room.fmuc.remembered-messages` | 1000 | messages remembered (R28), raised to the room's history size when that is larger; also the relayed private messages remembered (R31) |
| `xmpp.muc.room.fmuc.link.window-size` | 8 | repair stanzas before a window ping (R82); 0 sends repairs unpaced |
| `xmpp.muc.room.fmuc.link.queue-bound` | 10000 | stanzas waiting for one peer server (R82) |
| `xmpp.muc.room.fmuc.max-servers-remembered` | 1000 | servers in the drop log and in the record of link progress |
| `xmpp.muc.room.fmuc.log.warn-interval` | 1 minute | shortest time between two warnings for one sending domain (R72) |
| `xmpp.muc.room.fmuc.max-clock-ahead` | 1 minute | how far ahead a subject change may be dated (R49) |

Kept in code: the margin taken off `since` at a rejoin (one minute), the part of the probe timeout after which a window ping is repeated (a third), the one-second tick and the bounds of the timing settings, the five-second wait for sending to stop at shutdown, the cache of resolved settings, and the length of a service property's name.

**Kicks from federated rooms** (R87): whether a room carries out a kick that a federated room announces for one of its own users, once the kicker is established as a moderator there. On by default. `FMUCServiceSettings.carriesOutRemoteKicks` resolves it as the room's own setting, else the peer server's override (found as for the timings), else the service default; each level overrides the one below in both directions. They are service properties: `fmuc.remote-kicks` (stored only when off), `remote-kicks=true|false` among the entries of `fmuc.peer.<domain>`, and `fmuc.room-remote-kicks.<room name>`, removed when the room is destroyed.

**Per room** (the room's Federation page): federation on or off, the outbound peer, the permitted rooms, one bare room address per line, and the room's kick setting. An empty list permits no room.

## 7. Persistence

Stored:

- **Room settings** in the room's own `ofMucRoom` columns: `fmucEnabled`, `fmucOutboundNode`, `fmucOutboundMode` and `fmucInboundNodes` (the permitted list). There is no schema change.
- **The high-water mark**, as the service property `fmuc.highwatermark.<room name>`: the outbound peer's bare address and the latest timestamp received from it. It is kept only for a room whose history is reloaded after a restart (a persistent room that logs its conversation), and written when the outbound federation changes phase and when the service shuts down, never for each stanza. After a crash it is therefore older than the last stanza, which asks for more history than was missed; duplicates are recognised by identity. It is removed when the room is destroyed, federation is switched off for it, or its outbound peer changes.
- **Service settings** (section 6), as service properties.

FMUC writes and removes its service properties by their exact names (`MUCPersistenceManager.setExactProperty` and `deleteExactProperty`): the ordinary removal also removes every property whose name starts with the one given, which would take the mark of room `ops2` with that of `ops`, and the ordinary write drops a trailing dot. `setExactProperty` reports a failed database write and leaves memory unchanged, so the mark is written again at the next attempt. An exact removal reaches the other cluster nodes as its own event type (`MUCServicePropertyClusterEventTask.Type.deletedExact`).

In memory only: every `FMUCState` (federations, deadlines, the pending answer, the message memory, which is rebuilt from the room's history when needed), `FMUCRoomLocalState`, the ticker's registrations, the send queues and link progress, and the drop log. Remote occupants are in-memory `MUCOccupant` entries, restored by the next join. After a restart a joining room joins when its first user returns, with `since` when it kept a mark from the same peer; a joined room waits to be joined. The server that stayed up finds out through a failure, an end notice sent in answer to stray traffic, or the returning room's first-join marker.

## 8. Testing

Unit tests are in `xmppserver/src/test/java/org/jivesoftware/openfire/muc/spi`. Tests named after a class (`FMUCFederationTest`, `FMUCLinkSupervisorTest`, `FMUCPeerTransmitTest`, `FMUCSynchroniserTest`, `FMUCStanzasTest` and others) test one part; the `FederatedRoom*Test` classes test a behaviour across a pair or chain of rooms. They need no server: `FMUCHandler` has constructors that take an `FMUCRoom`, an outbox, a `Clock` and a sender, and `FMUCFakeRoom` and `FMUCTestHarness` connect handlers with a controllable clock. `MUCRoomFederatedOccupantTest` and `MUCServiceFederationServletTest` cover the room and the settings page.

Integration tests are in the separate `openfire-integration-tests` project (the `Fmuc*IT` classes in `org.igniterealtime.openfire.integration.federation`). They run two Openfire servers in the Docker Compose federation environment. Maven profiles select the runs: `fmuc` (the profile's behaviour, including restarts, crashes and host failures of either server), `fmuc-stream-management` (the same with Stream Management between the servers), `fmuc-network` (impaired links) and `fmuc-soak` (a seeded convergence soak). `FakeFmucNode` plays a peer at the wire level, including one that follows only the published XEP.

## 9. Limits

- **A permitted peer is trusted with the room.** By default it is trusted with how many occupants it announces: there is no limit on occupants through one node unless `xmpp.muc.room.fmuc.max-occupants-per-node` sets one, and the administrators of the two servers set up their rooms between themselves. Each other limit (section 6) can be set to no limit, which removes the protection it gives. It learns the real addresses of the room's occupants, also in a semi-anonymous room, can announce any role for its own occupants, and can remove any local occupant other than an owner or admin by a kick (R87). Within a collision's window it can refuse a local occupant's announcement (R25). It can attribute history to the nickname of a local user who has left and holds no reservation (R46). A returned private message reaches a local occupant only for a message the room relayed to that nickname, and without what the node put in it (R31).
- **Not yet supported in a cluster.** While clustering is enabled in the configuration or started, every room behaves as with FMUC switched off, and the admin console shows why. Reading the configuration keeps a node from federating on its own at start-up, before the clustering plugin starts clustering, and after it leaves a cluster while clustering stays enabled; the cost is that a single server with `clustering.enabled` set and no clustering plugin does not federate either. State is in one store keyed by room address and holds serialisable values, so a later change can share it across a cluster by replacing the store; that change has to decide which node sends to a peer server, how order is kept across nodes, and what a node leaving means for its federations.
- **A break that resumption repairs is a failure unless a hold is set.** With the resumption hold at zero, its default, a break of the link that Stream Management later repairs without loss, but that lasts longer than the probe and link timeouts, is declared a failure, and occupants see the other side leave and return (R90). A hold avoids that, at the cost of finding out about a stopped or crashed peer later by up to the hold; it is bounded because Openfire keeps trying to resume a session for up to its detach timeout (two minutes by default), longer than a crashed peer should stay listed. Detaching and resuming are not announced by Openfire, so a detach is seen when the connection closes (for a connection the listener was told of) or on the next tick; a resumption is seen on the next tick.
- **A stalled connection is closed for everything on it.** The outgoing session that a room closes after an unanswered probe (R91) carries everything the service sends to that domain, and Openfire may reuse it for other pairs of domains of the two servers. That traffic sees a broken connection and a new one is opened on demand; a stanza already written to the stalled connection and not delivered is lost with it, whether or not Stream Management is enabled. With Stream Management the stream is abandoned before the close, so it is not resumed and nothing unacknowledged is sent again over a new connection: the stalled connection can still deliver it, and a peer that follows only the published XEP would show a message sent again twice. An unacknowledged message is returned to its sender as an error that names this server as the entity that generated it; a presence is dropped, and registered listeners are told of it. An abandoned stream never carries on: a session that was detached before the close is ended at once, and one that was being resumed at that moment has the connection it is resumed on closed when the resumption completes (`RequestingStreamManager.onResume`). The other rooms that sent over the closed connection are interrupted when something they sent by then is unconfirmed, and join again. The incoming session is left to the peer, which closes it when its own probe goes unanswered; a peer that does not probe (one that follows only the published XEP) recovers a stall of its own connection only as TCP does.
- **Window and queue.** The window size (eight stanzas by default) and the queue bound (ten thousand stanzas per peer server by default) are settings (section 6). Eight stanzas cross a 2.4 kbit/s link in about twenty seconds, within the default probe timeout. That leaves about 11 seconds of margin, so other traffic on the link at about a third of its capacity, together with one segment lost near the end of a window, can make a working federation fail and be repaired.
- **Repair is by join.** During a repair a room's own live messages to that peer wait until its repair has crossed, to keep its order. An exchange that keeps moving slowly is never timed out. A peer that follows only the published XEP answers a join request only once, so it cannot be repaired after a failure.
- **Not recovered**: messages older than the room's history holds (including, after the memory of messages is rebuilt, a message from a peer older than the oldest a full history holds), messages without a body, what a crashed server had accepted and not yet sent, and a subject set on the joining side while the federation was down (the joined side's subject replaces it at the join).
