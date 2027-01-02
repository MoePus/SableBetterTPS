\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/ChunkSectionMigrator.java sha256:a5fe15827966efc9462ee14b43e49e8d131439bf292001b96b957a4b56b20ddc
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/VaultFileOps.java sha256:a185c0ca206ceee381bc430644bcd4776554d2dea011024cec6baf13726c2c4b
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/StructureVaultStore.java sha256:379ecc3383c79654483b8ecfa94473fd9804f633504c021274e6bd80826bdd1b
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/InFlightTransferWal.java sha256:ff514b79a55321ed81d7e1f6dcdc25dcaee2488c5c45d8b08e1998bc9e5cec2a
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/MigrationRecoveryOps.java sha256:b718842ba5fa0f5956cc6c069cf4f7f7c713243eb302073556d68763b7111a97
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/StructureMigrationEngine.java sha256:b96f5d51a3be377f6d3930e46d16cf181b16e6fada614b70e4910313f076850c
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:fc88cf1110c84757d7db1068871260fb49921b857fe159189940a7348fe4a411
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:8e390b53d449f77ede5ce1b83b3307f28c96aff90e1f58760fe16aca8dd97516
------------------------- MODULE UnpackCheckpoint -------------------------
CONSTANT Members
VARIABLES s, g, r, pc, verified, crashed, sealed, removed, repacked
S == INSTANCE CheckpointSave
G == INSTANCE CheckpointGate
R == INSTANCE CheckpointRecovery
vars == <<s,g,r,pc,verified,crashed,sealed,removed,repacked>>
history == <<verified,crashed,sealed,removed,repacked>>
Init ==
    /\ S!Init /\ \E tp \in BOOLEAN : G!Init(tp)
    /\ r = "idle" /\ pc = "prepare"
    /\ verified = FALSE /\ crashed = FALSE /\ sealed = FALSE /\ removed = {} /\ repacked = FALSE

Save ==
    /\ UNCHANGED <<g, history>>
    /\ \/ /\ pc = "prepare" /\ S!Prepare /\ UNCHANGED r
          /\ pc' = IF s'.pending = {} THEN "stage" ELSE "abort"
       \/ pc = "stage" /\ S!Stage /\ pc' = "write" /\ UNCHANGED r
       \/ pc = "write" /\ S!Install /\ pc' = "publish" /\ UNCHANGED r
       \/ pc = "publish" /\ S!Publish /\ pc' = "check" /\ UNCHANGED r
       \/ pc = "abort" /\ pc' = "cleanup" /\ r' = "purge" /\ UNCHANGED s

Decide ==
    /\ pc = "check" /\ pc' = "cleanup" /\ UNCHANGED <<s,crashed,removed,repacked>>
    /\ \E markOk \in BOOLEAN :
        /\ verified' = (markOk /\ s.published = Members /\ s.disk = Members)
        /\ IF S!Receipt /\ markOk THEN G!Seal /\ sealed' = TRUE /\ r' = "retire"
           ELSE UNCHANGED <<g,sealed>> /\ r' = "purge"

SourceFailure ==
    /\ pc = "cleanup" /\ r = "retire" /\ G!DetachFailed
    /\ UNCHANGED <<s,r,pc,history>>
RetryUnpack == G!RetryClaim /\ UNCHANGED <<s,r,pc,history>>

Compensate ==
    /\ pc = "cleanup" /\ UNCHANGED history
    /\ \/ R!Purged /\ S!Purge /\ UNCHANGED <<pc,g>>
       \/ R!Restored /\ G!Restore /\ UNCHANGED <<pc,s>>
       \/ R!Retired /\ G!Retire /\ UNCHANGED <<pc,s>>
       \/ R!Finished /\ G!Forget /\ pc' = "done" /\ UNCHANGED s

Crash ==
    /\ ~crashed /\ crashed' = TRUE /\ S!Restart
    /\ R!Boot(g.wal, s.disk, {}) /\ pc' = IF r' = "idle" THEN "done" ELSE "cleanup"
    /\ UNCHANGED <<g,verified,sealed,removed,repacked>>

\* Native deletion may bypass the API even while the backup is locked.
Remove ==
    /\ sealed /\ ~repacked
    /\ \E ids \in SUBSET s.disk :
          ids # {} /\ S!Dismantle(ids) /\ removed' = removed \cup ids
    /\ UNCHANGED <<pc,g,r,verified,crashed,sealed,repacked>>
Repack ==
    /\ sealed /\ G!Allowed /\ ~repacked /\ removed = {}
    /\ repacked' = TRUE /\ S!Purge /\ UNCHANGED <<pc,g,r,verified,crashed,sealed,removed>>

\* Finite I/O failures: a locked file or missed tick may stutter arbitrarily.
\* Weak fairness only on the protocol; no fairness on autosave, API or restart.
Work == Save \/ Decide \/ Compensate
Next == Work \/ SourceFailure \/ RetryUnpack \/ Crash \/ Remove \/ Repack \/ UNCHANGED vars
Spec == Init /\ [][Next]_vars /\ WF_vars(Work)
NoStaleReclaim == pc \in {"stage","write","publish","check"} => s.queue = {} /\ s.pending = {}
Protected == g.backup = "held" => ~G!Allowed
NoDuplicate == g.backup = "active" => s.disk = {} /\ ~sealed /\ ~repacked
Conserved == (g.source \/ g.backup # "none" \/ repacked \/ s.disk \cup removed = Members)
CommitSound == (sealed = verified) /\ (sealed /\ ~repacked => s.disk \cup removed = Members)
Settled == G!Allowed => ~(g.backup = "held") /\ (~sealed \/ ~g.source)
ClaimSafe == (~sealed /\ g.backup # "none") => g.claim
ReplySafe == (g.result = "ok" => sealed /\ ~g.source)
             /\ (sealed /\ g.source => ~G!Allowed)
             /\ (sealed /\ G!Allowed => g.result # "waiting")
Unlock == <>G!Allowed
==============================================================================
