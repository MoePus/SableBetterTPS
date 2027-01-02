\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/ChunkSectionMigrator.java sha256:a5fe15827966efc9462ee14b43e49e8d131439bf292001b96b957a4b56b20ddc
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/StructureVaultStore.java sha256:379ecc3383c79654483b8ecfa94473fd9804f633504c021274e6bd80826bdd1b
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/VaultFileOps.java sha256:a185c0ca206ceee381bc430644bcd4776554d2dea011024cec6baf13726c2c4b
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/InFlightTransferWal.java sha256:ff514b79a55321ed81d7e1f6dcdc25dcaee2488c5c45d8b08e1998bc9e5cec2a
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/MigrationRecoveryOps.java sha256:b718842ba5fa0f5956cc6c069cf4f7f7c713243eb302073556d68763b7111a97
\* Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/StructureMigrationEngine.java sha256:b96f5d51a3be377f6d3930e46d16cf181b16e6fada614b70e4910313f076850c
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:fc88cf1110c84757d7db1068871260fb49921b857fe159189940a7348fe4a411
\* Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:8e390b53d449f77ede5ce1b83b3307f28c96aff90e1f58760fe16aca8dd97516
-------------------------- MODULE CheckpointRecovery --------------------------
CONSTANT Members
VARIABLE r
\* Only the WAL and persistent projection survive a restart. A sealed target
\* may no longer exist. Absence is not permission to reverse a sealed decision.
Decision(wal, visible, unknown) ==
    CASE wal = "sealed" -> "retire"
           [] wal = "staging" -> "purge"
           [] wal = "none" -> "idle"
           [] unknown # {} -> "hold"
           [] visible = Members -> "seal"
           [] visible = {} -> "restoreLegacy"
           [] OTHER -> "hold"

Boot(wal, visible, unknown) == r' = Decision(wal, visible, unknown)

Purged == r = "purge" /\ r' = "restore"
Restored == r = "restore" /\ r' = "forget"
Retired == r = "retire" /\ r' = "forget"
Finished == r = "forget" /\ r' = "idle"

\* Standalone finite evidence matrix for pre-barrier WALs. Mixed or unknown
\* evidence is fail-closed, not a promise of unconditional progress.
LegacyInit ==
    \E known \in SUBSET Members : \E unknown \in SUBSET (Members \ known) :
        r = [known |-> known, unknown |-> unknown, action |-> "read"]
LegacyNext ==
    IF r.action = "read" THEN r' = [r EXCEPT !.action = Decision("legacy", r.known, r.unknown)]
    ELSE UNCHANGED r
LegacySpec == LegacyInit /\ [][LegacyNext]_r /\ WF_r(LegacyNext)
LegacyEvidence ==
    r.action # "read" =>
      /\ (r.action = "seal") = (r.known = Members)
      /\ (r.action = "restoreLegacy") = (r.known = {} /\ r.unknown = {})
      /\ (r.action = "hold") = (r.unknown # {} \/ (r.known # {} /\ r.known # Members))
Classified == <>(r.action # "read")
==============================================================================
