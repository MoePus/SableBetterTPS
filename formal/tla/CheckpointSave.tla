\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/StructureMigrationEngine.java sha256:b96f5d51a3be377f6d3930e46d16cf181b16e6fada614b70e4910313f076850c
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:fc88cf1110c84757d7db1068871260fb49921b857fe159189940a7348fe4a411
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:8e390b53d449f77ede5ce1b83b3307f28c96aff90e1f58760fe16aca8dd97516
---------------------------- MODULE CheckpointSave ----------------------------
CONSTANT Members
VARIABLE s
\* One slot per member; an old deletion may have already drained without the
\* holding map noticing. No receipt is issued by a dimension save notification.
Init ==
    \E queued \in SUBSET Members: \E pending \in SUBSET queued :
        s = [pending |-> pending, queue |-> queued, proposal |-> {},
             disk |-> {}, published |-> {}]

Prepare ==
    \E drained \in SUBSET s.pending :
        LET left == s.pending \ drained IN
        s' = [s EXCEPT !.pending = left, !.queue = @ \cap left]

Stage ==
    \E allocated \in SUBSET Members :
        s' = [s EXCEPT !.proposal = allocated \ s.pending]

\* Atomic journal generation, not independently successful per-member writes.
Install ==
    \E ok \in BOOLEAN :
        s' = [s EXCEPT !.disk = IF ok /\ s.proposal = Members THEN s.proposal ELSE {}]

Publish ==
    \E badEvidence \in SUBSET Members :
        s' = [s EXCEPT !.published = (s.disk \ s.queue) \ badEvidence]

Receipt == s.published = Members /\ Members # {}
Restart == s' = [s EXCEPT !.proposal = {}, !.published = {}]
Purge == s' = [s EXCEPT !.disk = {}, !.published = {}]
Dismantle(ids) == s' = [s EXCEPT !.disk = @ \ ids, !.published = @ \ ids]
==============================================================================
