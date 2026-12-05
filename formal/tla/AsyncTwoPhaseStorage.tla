\* Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/ServerLevelSaveMixin.java sha256:79623ce32662e3d061f26352697e0a228898a8bed27af1db6d6b06fedf5fd3c8
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/AsyncSaveScope.java sha256:d3e4c2386c3321c8a931b8570b653641acdfee87700575479dd440e43be1d07a
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/ConcurrentChunkStatusQueue.java sha256:8f2b22eeac957ca6f114221581b4470c596bb90750914e803081c7b450fb9426
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:31bf9fb9c2f02075aea7f23705723a5a6d09a01080ee16d8ffc66c99d156633c
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/RollbackJournal.java sha256:507d220a78ea14532cfcc789e9411345cd04338e5b5673cc7a4c47229362c284
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SectorFileStore.java sha256:46dfa96e04db06e32bf569b60a04b027b909e42b1a813104bc585d4cc10af283
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelCodec.java sha256:87985ba8b9128fbee1ab101e5ad2d85ee5e14275ffe00ce565bb664d759c1ed5
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:161b01da14335f6c04a7ff183c78133724a05102d35e2672b91cce64c130e6fd
------------------------- MODULE AsyncTwoPhaseStorage -------------------------
EXTENDS Naturals

CONSTANTS Ships, Chunks, Slots, MaxGen, MaxCrashes, MaxInputs, Empty, Absent
Versions == 0..MaxGen
Sectors == 1..6
Blank(keys, value) == [k \in keys |-> value]
NoIndex == Blank(Chunks, {})
NoPayload == Blank(Slots, Empty)
NoSector == Blank(Slots, Empty)
NoWriteSector == [p \in {} |-> Empty]
NoOverlay == [payload |-> Blank(Slots, Absent), index |-> Blank(Chunks, Absent)]
Entry(g, value) == [gen |-> g, value |-> value]
Entries(values) == {Absent} \cup [gen : Versions, value : values]
Locations == [chunk : Chunks, slot : Slots \cup {Empty}, version : Versions]
DirectPayload == <<Absent, 0>>
Payloads == {Empty, DirectPayload} \cup (Ships \X Versions)
Targets(index) == UNION {index[c] : c \in Chunks}

VARIABLES acknowledged, tombstones, replay, disk, overlay, logical, issued, retired, gen, queued, io, completed,
          waiting, syncedLive, syncedDeleted, crashes, status, inputs
vars == <<acknowledged, tombstones, replay, disk, overlay, logical, issued, retired, gen, queued, io, completed,
          waiting, syncedLive, syncedDeleted, crashes, status, inputs>>

durableDiskIndex == disk.index
durableDiskPayload == disk.payload
Read(entry, durable) == IF entry = Absent THEN durable ELSE entry.value
ForegroundReadIndex(c) == Read(overlay.index[c], durableDiskIndex[c])
ForegroundReadPayload(p) == Read(overlay.payload[p], durableDiskPayload[p])
Index == [c \in Chunks |-> ForegroundReadIndex(c)]
UsedSlots == Targets(durableDiskIndex)
ReservedSlots == Targets(Index) \ UsedSlots
PendingReclaimSlots == {p \in Slots : retired[p] # 0}
occupiedSlots == {p \in Slots : durableDiskPayload[p] # Empty}
FreeSlots == Slots \ (occupiedSlots \cup UsedSlots \cup ReservedSlots \cup PendingReclaimSlots)

IndexedShips(i, d) == {s \in Ships : \E p \in Targets(i), v \in Versions : d[p] = <<s, v>>}
LocationsOn(i, d) ==
  [s \in Ships |-> IF s \in IndexedShips(i, d)
     THEN LET p == CHOOSE p \in Targets(i) : \E v \in Versions : d[p] = <<s, v>>
              c == CHOOSE c \in Chunks : p \in i[c]
          IN [chunk |-> c, slot |-> p, version |-> d[p][2]]
     ELSE Empty]

Batch == [gen |-> gen, index |-> Index,
          payload |-> [p \in Slots |-> IF p \in Targets(Index) THEN ForegroundReadPayload(p)
                                      ELSE Empty],
          deleted |-> {s \in issued : logical[s] = Empty}]
BatchType == [gen : Versions, index : [Chunks -> SUBSET Slots],
              payload : [Slots -> Payloads], deleted : SUBSET Ships]
Idle == [pc |-> "idle", batch |-> Absent, journal |-> Absent, pages |-> {}, writeSector |-> NoWriteSector]
Writing == io.pc # "idle"
DurableShips == IndexedShips(durableDiskIndex, durableDiskPayload)
NoStatus == Blank(Chunks, Absent)
StatusInit == [queue |-> NoStatus, snapshot |-> Absent, since |-> NoStatus, loaded |-> {}]

Init ==
  /\ acknowledged = Blank(Ships, 0) /\ tombstones = {} /\ replay = Absent
  /\ LET s == CHOOSE s \in Ships : TRUE
         c == CHOOSE c \in Chunks : TRUE
         p == CHOOSE p \in Slots : TRUE
     IN disk \in {[gen |-> 0, direct |-> {}, payload |-> NoPayload, sector |-> NoSector, index |-> NoIndex],
                  [gen |-> 0, direct |-> {p}, payload |-> [NoPayload EXCEPT ![p] = DirectPayload],
                              sector |-> [NoSector EXCEPT ![p] = 1], index |-> NoIndex],
                  [gen |-> 0, direct |-> {}, payload |-> [NoPayload EXCEPT ![p] = <<s, 0>>],
                              sector |-> [NoSector EXCEPT ![p] = 1],
                              index |-> [NoIndex EXCEPT ![c] = {p}]]}
  /\ overlay = NoOverlay /\ logical = LocationsOn(disk.index, disk.payload) /\ issued = DurableShips
  /\ retired = Blank(Slots, 0) /\ gen = 0
  /\ queued = Absent /\ io = Idle /\ completed = 0 /\ waiting = Absent
  /\ syncedLive = DurableShips /\ syncedDeleted = {} /\ crashes = 0 /\ status = StatusInit /\ inputs = 0

\* Top-level stageChanges publishes payload and index overlays atomically under stateLock.
LastSlot(s) == IF logical[s] = Empty THEN Empty ELSE logical[s].slot
ReserveSlot(s, c) ==
  IF LastSlot(s) = Empty THEN FreeSlots
  ELSE IF logical[s].chunk # c THEN FreeSlots
  ELSE LET p == LastSlot(s) IN
    IF ForegroundReadPayload(p)[1] = s /\ (p \notin UsedSlots \/ durableDiskPayload[p][1] = s)
    THEN {p} ELSE {}

ExternalInput == inputs < MaxInputs /\ inputs' = inputs + 1

CreateLive(s, c) ==
  /\ ExternalInput /\ waiting = Absent /\ s \notin issued
  /\ logical' = [logical EXCEPT ![s] = [chunk |-> c, slot |-> Empty, version |-> gen]]
  /\ issued' = issued \cup {s}
  /\ UNCHANGED <<disk, overlay, retired, gen, queued, io, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

SaveSnapshot(s, c) ==
  /\ ExternalInput /\ waiting = Absent /\ gen < MaxGen
  /\ logical[s] # Empty \/ s \notin issued
  /\ ReserveSlot(s, c) # {}
  /\ LET p == CHOOSE p \in ReserveSlot(s, c) : TRUE
         g == gen + 1
         old == LastSlot(s)
         moved == old # Empty /\ old # p
         nextIndex(k) == (Index[k] \ {old}) \cup (IF c = k THEN {p} ELSE {})
     IN /\ logical' = [logical EXCEPT ![s] = [chunk |-> c, slot |-> p, version |-> g]]
        /\ overlay' = [payload |-> [q \in Slots |->
                       IF q = p THEN Entry(g, <<s, g>>) ELSE
                       IF moved /\ q = old THEN Entry(g, Empty) ELSE overlay.payload[q]],
                       index |-> [k \in Chunks |-> IF nextIndex(k) # Index[k]
                                THEN Entry(g, nextIndex(k)) ELSE overlay.index[k]]]
        /\ retired' = IF moved THEN [retired EXCEPT ![old] = g] ELSE retired
        /\ gen' = g /\ issued' = issued \cup {s}
  /\ UNCHANGED <<disk, queued, io, completed, waiting, syncedLive, syncedDeleted, crashes, status>>

DeleteShip(s) ==
  /\ tombstones' = tombstones \cup {s}
  /\ ExternalInput /\ waiting = Absent /\ gen < MaxGen /\ logical[s] # Empty
  /\ LET p == LastSlot(s)
         c == logical[s].chunk
         g == gen + 1
     IN /\ logical' = [logical EXCEPT ![s] = Empty]
        /\ overlay' = IF p = Empty THEN overlay ELSE [overlay EXCEPT !.index[c] = Entry(g, Index[c] \ {p}),
                                      !.payload[p] = Entry(g, Empty)]
        /\ retired' = IF p = Empty THEN retired ELSE [retired EXCEPT ![p] = g]
        /\ gen' = g
  /\ UNCHANGED <<disk, issued, queued, io, completed, waiting, syncedLive, syncedDeleted, crashes, status>>

Enqueue == IF completed = gen \/ (Writing /\ io.batch.gen = gen) THEN queued ELSE Batch
SubmitAsyncSave ==
  /\ waiting = Absent /\ queued # Enqueue /\ queued' = Enqueue
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, io, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

SyncFlushAndWait ==
  /\ waiting = Absent /\ (\A s \in Ships : logical[s] # Empty => LastSlot(s) # Empty)
  /\ waiting' = gen /\ queued' = Enqueue
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, io, completed,
                 syncedLive, syncedDeleted, crashes, status>>

\* ServerLevelSaveMixin enters AsyncSaveScope(!flush), routing flush=FALSE to async submit
\* and flush=TRUE to synchronous flush.
AsyncSaveScopeEnabled(flush) == ~flush
SaveWithScope(flush) ==
  IF AsyncSaveScopeEnabled(flush) THEN SubmitAsyncSave ELSE SyncFlushAndWait

ReturnSuccess ==
  /\ acknowledged' = [s \in Ships |-> IF logical[s] = Empty THEN acknowledged[s] ELSE logical[s].version]
  /\ waiting # Absent /\ waiting = completed /\ waiting' = Absent
  /\ syncedLive' = syncedLive \cup {s \in Ships : logical[s] # Empty}
  /\ syncedDeleted' = syncedDeleted \cup {s \in issued : logical[s] = Empty}
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, queued, io, completed, crashes, status>>

StartIO ==
  /\ ~Writing /\ queued # Absent
  /\ LET new == {p \in Slots : queued.payload[p] # Empty /\ disk.payload[p] = Empty}
         replaced == {p \in Slots : queued.payload[p] # Empty /\ disk.payload[p] # Empty
                                      /\ queued.payload[p] # disk.payload[p]}
         changes == {c \in Chunks : queued.index[c] # disk.index[c]}
     IN io' = [pc |-> "prepare", batch |-> queued, pages |-> {}, writeSector |-> NoWriteSector,
               journal |-> [allocated |-> new, old |-> [p \in replaced |-> disk.payload[p]],
                            oldSector |-> [p \in replaced |-> disk.sector[p]],
                            before |-> [c \in changes |-> disk.index[c]]]] /\ queued' = Absent
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

InstallJournal ==
  /\ io.pc = "prepare" /\ io' = [io EXCEPT !.pc = "payload"]
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, queued, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

JournalActive == io.pc \in {"payload", "index", "unlink"}
LiveSectors == {disk.sector[p] : p \in occupiedSlots}
PendingSectors == IF JournalActive THEN {io.journal.oldSector[p] : p \in DOMAIN io.journal.oldSector} ELSE {}
BatchSectors == {io.writeSector[p] : p \in DOMAIN io.writeSector}
FreePhysicalSectors == Sectors \ (LiveSectors \cup PendingSectors \cup BatchSectors)
FirstFitSector == CHOOSE sec \in FreePhysicalSectors : \A m \in FreePhysicalSectors : sec <= m

PayloadWrites == {p \in Slots : io.batch.payload[p] # Empty /\
                                io.batch.payload[p] # durableDiskPayload[p]}
IndexWrites == {c \in Chunks : io.batch.index[c] # durableDiskIndex[c]}
UnflushedDiskPayload(pages) ==
  [p \in Slots |-> IF p \in pages THEN io.batch.payload[p] ELSE durableDiskPayload[p]]
UnflushedDiskSector(pages) ==
  [p \in Slots |-> IF p \in pages THEN io.writeSector[p] ELSE disk.sector[p]]

WritePayloads ==
  /\ io.pc = "payload"
  /\ FreePhysicalSectors # {}
  /\ \E k \in PayloadWrites \ io.pages :
       LET sec == FirstFitSector
       IN io' = [io EXCEPT !.pages = @ \cup {k},
                           !.writeSector = [p \in DOMAIN io.writeSector \cup {k} |->
                                             IF p = k THEN sec ELSE io.writeSector[p]]]
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, queued, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

WriteIndices ==
  /\ io.pc = "index"
  /\ \E k \in IndexWrites \ io.pages : io' = [io EXCEPT !.pages = @ \cup {k}]
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, queued, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

ForcePayloads ==
  /\ io.pc = "payload" /\ io.pages = PayloadWrites
  /\ disk' = [disk EXCEPT !.payload = UnflushedDiskPayload(io.pages),
                          !.sector = UnflushedDiskSector(io.pages)]
  /\ io' = [io EXCEPT !.pc = "index", !.pages = {}, !.writeSector = NoWriteSector]
  /\ UNCHANGED <<inputs, overlay, logical, issued, retired, gen, queued, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status>>

Evict(entry, g, persisted) ==
  IF entry = Absent THEN Absent ELSE
  IF entry.gen <= g /\ entry.value = persisted THEN Absent ELSE entry

Restore(j, d) ==
  [d EXCEPT !.index = [c \in Chunks |-> IF c \in DOMAIN j.before THEN j.before[c] ELSE d.index[c]],
            !.payload = [p \in Slots |-> IF p \in j.allocated THEN Empty ELSE
                            IF p \in DOMAIN j.old THEN j.old[p] ELSE d.payload[p]],
            !.sector = [p \in Slots |-> IF p \in j.allocated THEN Empty ELSE
                            IF p \in DOMAIN j.oldSector THEN j.oldSector[p] ELSE d.sector[p]]]

Undo(d) == Restore(io.journal, d)

ForceIndices ==
  /\ io.pc = "index" /\ io.pages = IndexWrites
  /\ io' = [io EXCEPT !.pc = "unlink"]
  /\ UNCHANGED <<disk, overlay, logical, issued, retired, gen, queued, completed, waiting,
                 syncedLive, syncedDeleted, crashes, status, inputs>>

UnlinkJournal ==
  /\ io.pc = "unlink"
  /\ disk' = [disk EXCEPT !.gen = io.batch.gen, !.index = io.batch.index]
  /\ overlay' = [index |-> [c \in Chunks |-> Evict(overlay.index[c], io.batch.gen, disk'.index[c])],
                 payload |-> [p \in Slots |-> Evict(overlay.payload[p], io.batch.gen, disk'.payload[p])]]
  /\ io' = [io EXCEPT !.pc = "reclaim", !.journal = Absent, !.pages = {}]
  /\ syncedLive' = syncedLive \ io.batch.deleted
  /\ UNCHANGED <<inputs, logical, issued, retired, gen, queued, completed, waiting, syncedDeleted, crashes, status>>

Reclaimable ==
  {p \in PendingReclaimSlots : retired[p] <= io.batch.gen} \ (UsedSlots \cup Targets(Index))
ReclaimSlots ==
  /\ io.pc = "reclaim"
  /\ disk' = [disk EXCEPT !.payload = [p \in Slots |->
                             IF p \in Reclaimable THEN Empty ELSE durableDiskPayload[p]],
                          !.sector = [p \in Slots |->
                             IF p \in Reclaimable THEN Empty ELSE disk.sector[p]]]
  /\ retired' = [p \in Slots |-> IF p \in Reclaimable THEN 0 ELSE retired[p]]
  /\ overlay' = [overlay EXCEPT !.payload = [p \in Slots |->
                             Evict(overlay.payload[p], io.batch.gen, disk'.payload[p])]]
  /\ completed' = io.batch.gen /\ io' = Idle
  /\ UNCHANGED <<inputs, logical, issued, gen, queued, waiting, syncedLive, syncedDeleted, crashes, status>>

RawDisks ==
  CASE io.pc = "payload" ->
       {[disk EXCEPT !.payload = UnflushedDiskPayload(pages),
                     !.sector = UnflushedDiskSector(pages)] : pages \in SUBSET io.pages}
    [] io.pc = "unlink" -> {[disk EXCEPT !.index = io.batch.index]}
    [] io.pc = "index" ->
       {[disk EXCEPT !.index = [c \in Chunks |-> IF c \in pages THEN io.batch.index[c] ELSE disk.index[c]]] :
         pages \in SUBSET io.pages}
    [] OTHER -> {disk}

PossibleDisks ==
  CASE JournalActive -> {Undo(raw) : raw \in RawDisks}
    [] io.pc = "reclaim" ->
        {[disk EXCEPT !.payload = [p \in Slots |-> IF p \in Reclaimable THEN Empty ELSE durableDiskPayload[p]],
                      !.sector = [p \in Slots |-> IF p \in Reclaimable THEN Empty ELSE disk.sector[p]]]}
    [] OTHER -> {disk}

CommittedDeletions(d) ==
  IF Writing THEN (IF d.gen = io.batch.gen THEN io.batch.deleted ELSE {}) ELSE {}

FailIO ==
  /\ Writing /\ disk' \in PossibleDisks
  /\ syncedLive' = syncedLive \ CommittedDeletions(disk')
  /\ io' = Idle /\ waiting' = Absent
  /\ UNCHANGED <<inputs, overlay, logical, issued, retired, gen, queued, completed, syncedDeleted, crashes, status>>

RecoveredGen(d) ==
  LET seen == {d.gen} \cup {v \in Versions : \E p \in Slots, s \in Ships : d.payload[p] = <<s, v>>}
  IN CHOOSE g \in seen : \A v \in seen : v <= g

IsTombstonedPayload(val) ==
  val \in (Ships \X Versions) /\ val[1] \in tombstones

\* Restart deletion drain scans all regions and scrubs both indices and slots of tombstoned UUIDs.
MaskDeleted(d) ==
  [d EXCEPT !.index = [c \in Chunks |-> {p \in d.index[c] : ~IsTombstonedPayload(d.payload[p])}],
            !.payload = [p \in Slots |-> IF IsTombstonedPayload(d.payload[p]) THEN Empty ELSE d.payload[p]],
            !.sector = [p \in Slots |-> IF IsTombstonedPayload(d.payload[p]) THEN Empty ELSE d.sector[p]]]

RecoveryRecord ==
  [undo |-> IF JournalActive THEN io.journal ELSE Absent,
   clears |-> IF io.pc = "reclaim" THEN Reclaimable ELSE {}]

ReplayTarget(record, raw) ==
  IF record.undo # Absent THEN Restore(record.undo, raw)
  ELSE [raw EXCEPT !.payload = [p \in Slots |-> IF p \in record.clears THEN Empty ELSE raw.payload[p]],
                   !.sector = [p \in Slots |-> IF p \in record.clears THEN Empty ELSE raw.sector[p]]]

CrashAndRecover ==
  /\ crashes < MaxCrashes /\ crashes' = crashes + 1
  /\ \E raw \in RawDisks :
       LET target == ReplayTarget(RecoveryRecord, raw)
       IN /\ disk' = MaskDeleted(target)
          /\ replay' = [raw |-> raw, record |-> RecoveryRecord]
  /\ logical' = LocationsOn(disk'.index, disk'.payload)
  /\ gen' = RecoveredGen(disk') /\ completed' = disk'.gen
  /\ retired' = Blank(Slots, 0) /\ overlay' = NoOverlay /\ queued' = Absent
  /\ io' = Idle /\ waiting' = Absent /\ status' = StatusInit
  /\ syncedLive' = syncedLive \ (CommittedDeletions(disk') \cup tombstones)
  /\ UNCHANGED <<issued, syncedDeleted, inputs, tombstones, acknowledged>>

ReplayStep ==
  /\ replay # Absent
  /\ UNCHANGED <<disk, overlay, logical, issued, retired, gen, queued, io, completed,
                 waiting, syncedLive, syncedDeleted, status, inputs, tombstones, acknowledged>>
  /\ \/ /\ crashes < MaxCrashes /\ crashes' = crashes + 1 /\ UNCHANGED replay
     \/ /\ UNCHANGED crashes
        /\ LET target == ReplayTarget(replay.record, replay.raw)
           IN \/ /\ replay.raw = target /\ replay' = Absent
              \/ \E c \in Chunks : /\ replay.raw.index[c] # target.index[c]
                                   /\ replay' = [replay EXCEPT !.raw.index[c] = target.index[c]]
              \/ \E p \in Slots : /\ (replay.raw.payload[p] # target.payload[p]
                                      \/ replay.raw.sector[p] # target.sector[p])
                                  /\ replay' = [replay EXCEPT !.raw.payload[p] = target.payload[p],
                                                              !.raw.sector[p] = target.sector[p]]

RecoveredContent ==
  /\ replay # Absent => MaskDeleted(ReplayTarget(replay.record, replay.raw)) = disk
  /\ \A s \in syncedLive \ tombstones : \E p \in UsedSlots, v \in Versions :
      durableDiskPayload[p] = <<s, v>> /\ acknowledged[s] <= v
  /\ replay # Absent => tombstones \cap DurableShips = {}

PostChunkStatus(c, b) ==
  /\ ExternalInput
  /\ status' = [status EXCEPT !.queue[c] = b, !.since[c] =
                 IF status.snapshot = Absent THEN Absent
                 ELSE IF status.snapshot[c] # Absent THEN b ELSE Absent]
  /\ UNCHANGED <<disk, overlay, logical, issued, retired, gen, queued, io, completed,
                 waiting, syncedLive, syncedDeleted, crashes>>

DrainChunkStatus ==
  /\ waiting = Absent
  /\ \E c \in Chunks :
       LET snap == IF status.snapshot = Absent THEN NoStatus ELSE status.snapshot
       IN /\ snap[c] = Absent /\ status.queue[c] # Absent
          /\ status' = [status EXCEPT !.snapshot = [snap EXCEPT ![c] = status.queue[c]],
                                      !.queue[c] = Absent, !.since[c] = Absent]
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, queued, io, completed,
                 waiting, syncedLive, syncedDeleted, crashes>>

ApplyChunkStatus ==
  /\ status.snapshot # Absent /\ waiting = Absent
  /\ status' = [status EXCEPT !.snapshot = Absent, !.loaded = {c \in Chunks :
                    IF status.snapshot[c] = Absent THEN c \in status.loaded ELSE status.snapshot[c]}]
  /\ UNCHANGED <<inputs, disk, overlay, logical, issued, retired, gen, queued, io, completed,
                 waiting, syncedLive, syncedDeleted, crashes>>

CopyOnWrite ==
  /\ \A p \in Slots : (disk.payload[p] = Empty) <=> (disk.sector[p] = Empty)
  /\ \A p \in occupiedSlots : disk.sector[p] \in Sectors
  /\ \A p1, p2 \in occupiedSlots : p1 # p2 => disk.sector[p1] # disk.sector[p2]
  /\ IF io.pc = "payload" THEN
       /\ DOMAIN io.writeSector = io.pages
       /\ \A p \in io.pages : io.writeSector[p] \in Sectors \ (LiveSectors \cup PendingSectors)
       /\ \A p1, p2 \in io.pages : p1 # p2 => io.writeSector[p1] # io.writeSector[p2]
     ELSE TRUE

DirectSlotsPreserved == \A p \in disk.direct : durableDiskPayload[p] = DirectPayload /\ p \notin FreeSlots

JournalIsolation ==
  IF JournalActive THEN
    /\ \A d \in PossibleDisks : d.index = disk.index /\ \A p \in io.journal.allocated : d.payload[p] = Empty
    /\ io.journal.allocated \cap DOMAIN io.journal.old = {}
  ELSE io.pc = "prepare" \/ io.journal = Absent

TypeOK ==
  /\ gen \in Versions /\ completed \in 0..gen /\ disk.gen \in completed..gen
  /\ disk.payload \in [Slots -> Payloads] /\ disk.sector \in [Slots -> Sectors \cup {Empty}]
  /\ disk.index \in [Chunks -> SUBSET Slots]
  /\ logical \in [Ships -> Locations \cup {Empty}] /\ issued \subseteq Ships
  /\ retired \in [Slots -> Versions]
  /\ overlay.payload \in [Slots -> Entries(Payloads)] /\ overlay.index \in [Chunks -> Entries(SUBSET Slots)]
  /\ (queued = Absent \/ queued \in BatchType) /\ waiting \in {Absent} \cup Versions
  /\ IF Writing THEN io.batch \in BatchType ELSE io = Idle
  /\ io.pc \in {"idle", "prepare", "payload", "index", "unlink", "reclaim"}
  /\ io.pages \subseteq (IF io.pc = "payload" THEN Slots ELSE Chunks)
  /\ inputs \in 0..MaxInputs
  /\ syncedLive \subseteq Ships /\ syncedDeleted \subseteq Ships /\ crashes \in 0..MaxCrashes
  /\ status.queue \in [Chunks -> BOOLEAN \cup {Absent}]
  /\ status.since \in [Chunks -> BOOLEAN \cup {Absent}]
  /\ status.snapshot \in {Absent} \cup [Chunks -> BOOLEAN \cup {Absent}] /\ status.loaded \subseteq Chunks

DurableReferentialIntegrity == \A p \in UsedSlots : durableDiskPayload[p] # Empty
BatchOwnsSlots(b) == \A p \in Targets(b.index) :
  /\ p \notin FreeSlots
  /\ p \in UsedSlots => b.payload[p][1] = durableDiskPayload[p][1]
  /\ p \in Targets(Index) => b.payload[p][1] = ForegroundReadPayload(p)[1]
  /\ p \in PendingReclaimSlots => b.gen < retired[p]

NoPrematureSlotReuse ==
  /\ FreeSlots \cap occupiedSlots = {}
  /\ Targets(Index) \cap PendingReclaimSlots = {}
  /\ \A p \in Targets(Index) \cap UsedSlots : ForegroundReadPayload(p)[1] = durableDiskPayload[p][1]
  /\ Writing => BatchOwnsSlots(io.batch)
  /\ queued # Absent => BatchOwnsSlots(queued)

CrashPreservesLastSyncedShip == syncedLive \subseteq DurableShips
NoDeletedGhostAfterSync ==
  syncedDeleted \cap (DurableShips \cup IndexedShips(Index, [p \in Slots |-> ForegroundReadPayload(p)])) = {}
OverlayLinearizability ==
  /\ \A c \in Chunks : Index[c] = {logical[s].slot : s \in
                           {s \in Ships : IF LastSlot(s) # Empty THEN logical[s].chunk = c ELSE FALSE}}
  /\ \A s \in Ships : LastSlot(s) # Empty =>
       ForegroundReadPayload(logical[s].slot) = <<s, logical[s].version>>
  /\ \A p \in PendingReclaimSlots : ForegroundReadPayload(p) = Empty
ChunkStatusNoLostEvent == \A c \in Chunks :
  status.since[c] # Absent => status.queue[c] = status.since[c]

Progress == StartIO \/ InstallJournal \/ WritePayloads \/ ForcePayloads \/ WriteIndices
            \/ ForceIndices \/ UnlinkJournal \/ ReclaimSlots \/ FailIO \/ ReturnSuccess
EndOfInput ==
  /\ inputs = MaxInputs /\ waiting = Absent /\ io = Idle /\ queued = Absent
  /\ status.queue = NoStatus /\ status.snapshot = Absent /\ UNCHANGED vars

Next ==
  \/ ReplayStep
  \/ replay = Absent /\
     (CrashAndRecover \/
       (UNCHANGED replay /\
        (\/ (\E s \in Ships : DeleteShip(s)) /\ UNCHANGED acknowledged
         \/ ReturnSuccess /\ UNCHANGED tombstones
         \/ UNCHANGED <<tombstones, acknowledged>> /\
            (EndOfInput \/ (\E s \in Ships, c \in Chunks : CreateLive(s, c) \/ SaveSnapshot(s, c))
             \/ (\E flush \in BOOLEAN : SaveWithScope(flush))
             \/ StartIO \/ InstallJournal \/ WritePayloads \/ ForcePayloads
             \/ WriteIndices \/ ForceIndices \/ UnlinkJournal \/ ReclaimSlots \/ FailIO
             \/ (\E c \in Chunks, b \in BOOLEAN : PostChunkStatus(c, b)) \/ DrainChunkStatus \/ ApplyChunkStatus))))

Spec == Init /\ [][Next]_vars /\ WF_vars(Progress /\ Next)
FlushReturns == (waiting # Absent) ~> (waiting = Absent)
=============================================================================
