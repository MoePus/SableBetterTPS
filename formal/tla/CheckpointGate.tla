\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/ChunkSectionMigrator.java sha256:a5fe15827966efc9462ee14b43e49e8d131439bf292001b96b957a4b56b20ddc
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/StructureVaultStore.java sha256:379ecc3383c79654483b8ecfa94473fd9804f633504c021274e6bd80826bdd1b
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/VaultFileOps.java sha256:a185c0ca206ceee381bc430644bcd4776554d2dea011024cec6baf13726c2c4b
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/InFlightTransferWal.java sha256:ff514b79a55321ed81d7e1f6dcdc25dcaee2488c5c45d8b08e1998bc9e5cec2a
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/MigrationRecoveryOps.java sha256:b718842ba5fa0f5956cc6c069cf4f7f7c713243eb302073556d68763b7111a97
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/StructureMigrationEngine.java sha256:b96f5d51a3be377f6d3930e46d16cf181b16e6fada614b70e4910313f076850c
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:fc88cf1110c84757d7db1068871260fb49921b857fe159189940a7348fe4a411
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:8e390b53d449f77ede5ce1b83b3307f28c96aff90e1f58760fe16aca8dd97516
---------------------------- MODULE CheckpointGate ----------------------------
VARIABLE g
\* Target commit precedes the irreversible WAL decision. Retirement of the old
\* source/backup and deletion of the decision record are separate disk actions.
\* A live source models PACK or TELEPORT retirement; UNPACK instead owns a
\* player claim. The issued API result is not rewritten by later WAL cleanup.
Init(tp) ==
    g = [wal |-> "staging", source |-> tp, backup |-> IF tp THEN "none" ELSE "held",
         claim |-> ~tp, result |-> "waiting"]
Seal == g' = [g EXCEPT !.wal = "sealed", !.claim = FALSE]
Outcome(residual) == IF residual THEN "error" ELSE "ok"
DetachFailed ==
    /\ g.wal = "sealed" /\ g.source /\ g.result = "waiting"
    /\ g' = [g EXCEPT !.result = Outcome(g.source)]
Retire ==
    /\ g.wal = "sealed"
    /\ g' = [g EXCEPT !.source = FALSE, !.backup = "none",
             !.result = IF @ = "waiting" THEN Outcome(FALSE) ELSE @]

\* Retry after failed rollback, before any member UUIDs are available.
\* The caller discards a claim only on a definitive missing response.
Lookup == IF g.wal # "none" \/ g.backup = "held" THEN "pending"
          ELSE IF g.backup = "active" THEN "ready" ELSE "missing"
RetryClaim ==
    /\ g.claim
    /\ g' = [g EXCEPT !.claim = Lookup # "missing"]
Restore ==
    /\ g.wal = "staging"
    /\ g' = [g EXCEPT !.backup = IF @ = "held" THEN "active" ELSE @]
Forget == g' = [g EXCEPT !.wal = "none"]
Allowed == g.wal = "none"
==============================================================================
