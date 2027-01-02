-- Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/ChunkSectionMigrator.java sha256:a5fe15827966efc9462ee14b43e49e8d131439bf292001b96b957a4b56b20ddc
-- Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/VaultFileOps.java sha256:a185c0ca206ceee381bc430644bcd4776554d2dea011024cec6baf13726c2c4b
-- Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/StructureVaultStore.java sha256:379ecc3383c79654483b8ecfa94473fd9804f633504c021274e6bd80826bdd1b
-- Java-Source: src/main/java/com/moepus/sablebettertps/migration/vault/InFlightTransferWal.java sha256:ff514b79a55321ed81d7e1f6dcdc25dcaee2488c5c45d8b08e1998bc9e5cec2a
-- Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/MigrationRecoveryOps.java sha256:b718842ba5fa0f5956cc6c069cf4f7f7c713243eb302073556d68763b7111a97
-- Java-Source: src/main/java/com/moepus/sablebettertps/migration/engine/StructureMigrationEngine.java sha256:b96f5d51a3be377f6d3930e46d16cf181b16e6fada614b70e4910313f076850c
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:fc88cf1110c84757d7db1068871260fb49921b857fe159189940a7348fe4a411
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:8e390b53d449f77ede5ce1b83b3307f28c96aff90e1f58760fe16aca8dd97516
import SableBetterTpsVerify.TwoPhaseStorage

namespace SableBetterTpsVerify.UnpackCheckpoint
open Storage Lifecycle

/- Model a member returning to a previously occupied region. Slot 0 can be
   reused after deletion. The in-memory reclaim queue outlives a disk-only flush. -/
def packed (id : Nat) : MultiRegionState where
  owners := fun rs => if rs == (0, 0) then some id else none
  regionIndices := fun r => if r == 0 then [0] else []
  corruptSlots := []
  tombstones := [id]

def drain (complete : Bool) (s : MultiRegionState) :=
  drainDeletionsStep complete (fun _ => true) s

def prepare (id : Nat) (s : MultiRegionState) (queued ioOk complete : Bool) :
    Option (MultiRegionState × Bool) :=
  let pending := s.tombstones.contains id
  let next := if pending && ioOk then drain complete s else s
  if next.tombstones.contains id then none
  else some (next, queued && (next.owners (0, 0)).isSome)

def writeAndHydrate (id : Nat) (s : MultiRegionState) (queued : Bool) : Option Nat :=
  if s.tombstones.contains id then none
  else if (s.owners (0, 0)).isSome then some 1
  else if queued then none -- lookup skips a newly reused pointer still queued for deletion
  else some 0

theorem first_write_after_reuse (id : Nat) (queued : Bool) :
    let old := packed id
    let restore := fun s => (prepare id s queued true true).bind fun p => writeAndHydrate id p.1 p.2
    writeAndHydrate id old queued = none ∧ writeAndHydrate id (drain true old) true = none ∧
    restore old = some 0 ∧ restore (drain true old) = some 0 := by
  simp [packed, prepare, writeAndHydrate, drain, drainDeletionsStep]

theorem failed_drain_blocks_restore (id : Nat) (queued : Bool) :
    prepare id (packed id) queued false true = none ∧
    prepare id (packed id) queued true false = none := by
  simp [prepare, packed, drain, drainDeletionsStep]

structure Member where
  id : Nat
  pointer : Option Slot
  deleted : Bool
  staged : Bool
  unreadable : Bool

structure Disk where
  index : List Slot
  owner : Slot → Option Nat

def durable (disk : Disk) (m : Member) : Bool :=
  match m.pointer with
  | none => false
  | some p => !m.deleted && !m.staged && !m.unreadable &&
      disk.index.contains p && disk.owner p == some m.id

def fullReceipt (disk : Disk) (group : List Member) : Bool :=
  !group.isEmpty && group.all (durable disk)

theorem fullReceipt_iff_every_member_committed (d : Disk) (group : List Member) :
    fullReceipt d group = true ↔ group ≠ [] ∧ ∀ m ∈ group,
      ∃ p, m.pointer = some p ∧ m.deleted = false ∧ m.staged = false ∧
        m.unreadable = false ∧ p ∈ d.index ∧ d.owner p = some m.id := by
  have exactMember (m : Member) : durable d m = true ↔
      ∃ p, m.pointer = some p ∧ m.deleted = false ∧ m.staged = false ∧
        m.unreadable = false ∧ p ∈ d.index ∧ d.owner p = some m.id := by
    cases h : m.pointer <;> simp [durable, h, and_assoc]
  simp [fullReceipt, List.all_eq_true, exactMember]

/-- A failed first flush has no published pointer, even if a slot was reserved. -/
def afterSave (id p : Nat) (ok : Bool) : Member :=
  ⟨id, committedPointer (snapshotDisposition false true true) none
    (if ok then some p else none), false, !ok, false⟩

theorem failed_group_member_retains_backup (d : Disk) (id p : Nat) (before after : List Member) :
    fullReceipt d (before ++ afterSave id p false :: after) = false := by
  simp [fullReceipt, afterSave, durable, committedPointer, snapshotDisposition]

/-- The only irreversible decision is made after the entire group was checked
    and the WAL replacement succeeded. The same seal guards teleport source removal. -/
inductive Decision where
  | staging | targetDurable
  deriving DecidableEq

def sealTarget (d : Disk) (ms : List Member) (markOk : Bool) : Decision :=
  if fullReceipt d ms && markOk then .targetDurable else .staging

theorem seal_iff (d : Disk) (ms : List Member) (ok : Bool) :
    sealTarget d ms ok = .targetDurable ↔
    ms ≠ [] ∧ (∀ m ∈ ms, ∃ p, m.pointer = some p ∧ m.deleted = false ∧
      m.staged = false ∧ m.unreadable = false ∧ p ∈ d.index ∧ d.owner p = some m.id) ∧ ok = true := by
  simp [sealTarget, fullReceipt_iff_every_member_committed, and_assoc]

theorem failed_group_member_preserves_source (d : Disk) (id p : Nat)
    (before after : List Member) (ok : Bool) :
    sealTarget d (before ++ afterSave id p false :: after) ok = .staging := by
  simp [sealTarget, failed_group_member_retains_backup]

theorem successful_group_can_seal (id p : Nat) :
    sealTarget ⟨[p], fun q => if q == p then some id else none⟩ [afterSave id p true] true =
      .targetDurable := by
  simp [sealTarget, fullReceipt, afterSave, durable, committedPointer, snapshotDisposition]

/-- A cleanup attempt can fail at either file. Keep the two bits independent:
    removing the WAL before the unlink would expose a reachable orphan. -/
structure Files where
  backup : Bool
  wal : Bool
  deriving DecidableEq

def cleanup (f : Files) (unlinkOk deleteOk : Bool) : Files :=
  let remaining := f.backup && !unlinkOk
  ⟨remaining, f.wal && (remaining || !deleteOk)⟩

def retry (f : Files) (attempts : List (Bool × Bool)) :=
  attempts.foldl (fun state pair => cleanup state pair.1 pair.2) f

theorem cleanup_protects_backup (f : Files) (h : f.backup = true → f.wal = true)
    (attempts : List (Bool × Bool)) :
    (retry f attempts).backup = true → (retry f attempts).wal = true := by
  induction attempts generalizing f with
  | nil => exact h
  | cons a rest ih =>
    apply ih (cleanup f a.1 a.2)
    intro remaining
    have prev := (Bool.and_eq_true _ _).mp remaining
    simp [cleanup, h prev.1, prev.1, prev.2]

theorem finite_cleanup_failures_unlock (attempts : List (Bool × Bool)) :
    retry ⟨true, true⟩ (attempts ++ [(true,true)]) = ⟨false, false⟩ := by
  simp [retry, List.foldl_append, cleanup]

inductive Action where
  | purgeThenRestore | retire | hold
  deriving DecidableEq

/-- Only pre-barrier WALs lack a decision. A deliberate later dismantle may
    leave the exact same empty projection as a never-published destination. -/
def recovery (decision : Option Decision) (allPresent allAbsent unknown : Bool) : Action :=
  match decision with
  | some .targetDurable => .retire
  | some .staging => .purgeThenRestore
  | none =>
    if unknown then .hold else if allPresent then .retire
    else if allAbsent then .purgeThenRestore else .hold

theorem sealed_cleanup_never_reactivates (d : Disk) (ms : List Member) (ok present absent bad : Bool)
    (h : fullReceipt d ms = true) (written : ok = true) :
    recovery (some (sealTarget d ms ok)) present absent bad = .retire := by
  simp [sealTarget, h, written, recovery]

theorem ambiguous_legacy_holds (present absent : Bool) :
    recovery none present absent true = .hold ∧ recovery none false false false = .hold := by
  simp [recovery]

inductive Lookup where
  | pending | ready | missing
  deriving DecidableEq

/-- The archive ID is available before reading any member UUID. An orphaned
    unlink is ambiguous even if the WAL is absent. -/
def lookup (f : Files) (active : Bool) : Lookup :=
  if f.wal || f.backup then .pending else if active then .ready else .missing

def retainClaim (held : Bool) (reply : Lookup) : Bool :=
  held && reply != .missing

theorem claim_cleared_only_on_confirmed_absence (f : Files) (active : Bool) :
    retainClaim true (lookup f active) = false ↔
      f.wal = false ∧ f.backup = false ∧ active = false := by
  obtain ⟨backup, wal⟩ := f
  cases backup <;> cases wal <;> cases active <;> decide

/-- Group retirement is independent of target persistence. Check each member,
    including members after the first failure; none can be silently skipped. -/
structure Removal where
  live : Bool
  held : Bool
  ioFailed : Bool

def allDetached (attempts : List Removal) :=
  attempts.all fun m => !m.live && !m.held && !m.ioFailed

def moveSuccess (d : Disk) (group : List Member) (markOk : Bool) (attempts : List Removal) :=
  sealTarget d group markOk == .targetDurable && attempts.length == group.length && allDetached attempts

theorem success_requires_full_retirement (d : Disk) (group : List Member) (ok : Bool)
    (attempts : List Removal) (h : moveSuccess d group ok attempts = true) :
    sealTarget d group ok = .targetDurable ∧ attempts.length = group.length ∧
      ∀ m ∈ attempts, m.live = false ∧ m.held = false ∧ m.ioFailed = false := by
  simpa [moveSuccess, allDetached, List.all_eq_true, and_assoc] using h

theorem refusal_is_not_success (id p : Nat) :
    let d : Disk := ⟨[p], fun q => if q == p then some id else none⟩
    let outcome := moveSuccess d [afterSave id p true] true
    outcome [⟨true, false, false⟩] = false ∧ outcome [⟨false, false, false⟩] = true := by
  simp only [moveSuccess, successful_group_can_seal]
  simp [allDetached]

end SableBetterTpsVerify.UnpackCheckpoint
