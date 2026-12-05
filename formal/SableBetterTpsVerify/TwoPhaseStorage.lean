-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/ServerLevelSaveMixin.java sha256:79623ce32662e3d061f26352697e0a228898a8bed27af1db6d6b06fedf5fd3c8
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/SubLevelDataMixin.java sha256:0712218328b6e43b86f0444fe61b18bdef3919c92e6fc7f2157a0942b19ed753
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/SubLevelHoldingChunkMapMixin.java sha256:899a6545cfd5ab7ca2d022e37dc6968a67b023b628418efece693fc661f39157
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/SubLevelHoldingChunkMixin.java sha256:c63c25a1c625645cdc640ca76881e84a699038fadd1b4f62d86e25d2bf3ddb86
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/SubLevelSerializerMixin.java sha256:0e39dec2cc30ebd7e04158e136c3f3d3c8d18c61df7c2143672921823e6a49ca
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/storage/SubLevelStorageMixin.java sha256:1585b74445a345da9c314b91647c41f78f094ee213812fe0c698231b947e99db
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/AsyncSaveScope.java sha256:d3e4c2386c3321c8a931b8570b653641acdfee87700575479dd440e43be1d07a
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingMapEngine.java sha256:31bf9fb9c2f02075aea7f23705723a5a6d09a01080ee16d8ffc66c99d156633c
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/HoldingPromoter.java sha256:270cad6296fc9bafd3d579d3086ee302b3f1c7ab054299c2e52e6adeb6a20b17
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/RollbackJournal.java sha256:507d220a78ea14532cfcc789e9411345cd04338e5b5673cc7a4c47229362c284
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/SectorFileStore.java sha256:46dfa96e04db06e32bf569b60a04b027b909e42b1a813104bc585d4cc10af283
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelCodec.java sha256:87985ba8b9128fbee1ab101e5ad2d85ee5e14275ffe00ce565bb664d759c1ed5
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelStorageEngine.java sha256:161b01da14335f6c04a7ff183c78133724a05102d35e2672b91cce64c130e6fd
namespace SableBetterTpsVerify.Storage

abbrev Slot := Nat
abbrev Chunk := Nat
abbrev Index := Slot → Prop

structure Payload where
  ship : Nat
  version : Nat
  deriving DecidableEq

structure Entry (α : Type) where
  gen : Nat
  value : α

structure StorageState where
  overlayPayload : Slot → Option (Entry (Option Payload))
  overlayIndex : Chunk → Option (Entry Index)
  diskPayload : Slot → Option Payload
  diskIndex : Chunk → Index
  pendingReclaim : Slot → Option Nat
  reservedSlots : Slot → Prop
  durableGen : Nat
  currentGen : Nat

private def read (entry : Option (Entry α)) (disk : α) : α :=
  match entry with
  | some e => e.value
  | none => disk

def effectivePayload (s : StorageState) (p : Slot) := read (s.overlayPayload p) (s.diskPayload p)
def effectiveIndex (s : StorageState) (c : Chunk) := read (s.overlayIndex c) (s.diskIndex c)

def diskReferentialIntegrity (s : StorageState) :=
  ∀ c p, s.diskIndex c p → s.diskPayload p ≠ none

structure WellFormedStorage (s : StorageState) : Prop where
  disk : diskReferentialIntegrity s
  overlay : ∀ c p, effectiveIndex s c p → effectivePayload s p ≠ none
  retired : ∀ p, s.pendingReclaim p ≠ none → ∀ c, ¬effectiveIndex s c p
  reserved : ∀ p, s.reservedSlots p → s.pendingReclaim p = none ∧ ∀ c, ¬s.diskIndex c p
  generation : s.durableGen ≤ s.currentGen

def occupiedSlots (s : StorageState) (p : Slot) := s.diskPayload p ≠ none

def OverlayFresh (s : StorageState) : Prop :=
  (∀ p e, s.overlayPayload p = some e → s.durableGen < e.gen ∧ e.gen ≤ s.currentGen) ∧
  (∀ c e, s.overlayIndex c = some e → s.durableGen < e.gen ∧ e.gen ≤ s.currentGen)

def EmptyOverlay (s : StorageState) : Prop :=
  (∀ p, s.overlayPayload p = none) ∧ (∀ c, s.overlayIndex c = none)

theorem emptyOverlay_implies_overlayFresh (s : StorageState) (hempty : EmptyOverlay s) :
    OverlayFresh s := by
  refine ⟨fun p e hp => ?_, fun c e hc => ?_⟩
  · rw [hempty.1 p] at hp; cases hp
  · rw [hempty.2 c] at hc; cases hc

def fresh (s : StorageState) (p : Slot) :=
  s.pendingReclaim p = none ∧ ¬s.reservedSlots p ∧
  (∀ c, ¬s.diskIndex c p) ∧ (∀ c, ¬effectiveIndex s c p) ∧ ¬occupiedSlots s p

/-- Stages either a cross-chunk migration (`src ≠ dst`) or a same-chunk relocation (`src = dst`). -/
def stageMigration (s : StorageState) (src dst : Chunk) (old new : Slot) (data : Payload) :
    StorageState :=
  let gen := s.currentGen + 1
  { s with
    currentGen := gen
    overlayPayload := fun p =>
      if p = new then some ⟨gen, some data⟩ else
      if p = old then some ⟨gen, none⟩ else s.overlayPayload p
    overlayIndex := fun c =>
      if c = dst then some ⟨gen, fun p => p = new ∨ (p ≠ old ∧ effectiveIndex s c p)⟩ else
      if c = src then some ⟨gen, fun p => p ≠ old ∧ effectiveIndex s c p⟩ else s.overlayIndex c
    pendingReclaim := fun p => if p = old then some gen else s.pendingReclaim p
    reservedSlots := fun p => p = new ∨ (p ≠ old ∧ s.reservedSlots p) }

theorem stageMigration_preserves_overlayFresh (s : StorageState) (wf : WellFormedStorage s)
    (hfresh : OverlayFresh s) (src dst : Chunk) (old new : Slot) (data : Payload) :
    OverlayFresh (stageMigration s src dst old new data) := by
  have hgen := wf.generation
  refine ⟨fun p e hp => ?_, fun c e hc => ?_⟩
  · dsimp only [stageMigration] at hp ⊢
    by_cases hnew : p = new
    · subst hnew
      simp only [↓reduceIte, Option.some.injEq] at hp
      subst hp; dsimp; omega
    · by_cases hold : p = old
      · subst hold
        simp only [hnew, ↓reduceIte, Option.some.injEq] at hp
        subst hp; dsimp; omega
      · simp only [hnew, hold, ↓reduceIte] at hp
        obtain ⟨h1, h2⟩ := hfresh.1 p e hp
        omega
  · dsimp only [stageMigration] at hc ⊢
    by_cases hdst : c = dst
    · subst hdst
      simp only [↓reduceIte, Option.some.injEq] at hc
      subst hc; dsimp; omega
    · by_cases hsrc : c = src
      · subst hsrc
        simp only [hdst, ↓reduceIte, Option.some.injEq] at hc
        subst hc; dsimp; omega
      · simp only [hdst, hsrc, ↓reduceIte] at hc
        obtain ⟨h1, h2⟩ := hfresh.2 c e hc
        omega

theorem stage_migration_preserves_well_formed (s : StorageState) (wf : WellFormedStorage s)
    (src dst : Chunk) (old new : Slot) (data : Payload)
    (owner : ∀ c, effectiveIndex s c old ↔ c = src) (free : fresh s new) :
    WellFormedStorage (stageMigration s src dst old new data) := by
  have different : old ≠ new := fun eq => free.2.2.2.1 src (eq ▸ (owner src).2 rfl)
  let next := stageMigration s src dst old new data
  have targets (c p) : effectiveIndex next c p ↔
      (c = dst ∧ p = new) ∨ (p ≠ old ∧ effectiveIndex s c p) := by
    by_cases hd : c = dst <;> by_cases hs : c = src <;> by_cases ho : p = old <;>
      simp_all [next, effectiveIndex, stageMigration, read]
  refine ⟨wf.disk, ?_, ?_, ?_, Nat.le_succ_of_le wf.generation⟩
  · intro c p hp
    rcases (targets c p).1 hp with ⟨_, rfl⟩ | ⟨ho, active⟩
    · simp [effectivePayload, stageMigration, read]
    · have hn : p ≠ new := fun eq => free.2.2.2.1 c (eq ▸ active)
      simpa [effectivePayload, stageMigration, hn, ho] using wf.overlay c p active
  · intro p pending c active
    rcases (targets c p).1 active with ⟨_, rfl⟩ | ⟨ho, original⟩
    · simp [stageMigration, Ne.symm different, free.1] at pending
    · exact wf.retired p (by simpa [stageMigration, ho] using pending) c original
  · intro p reserved
    change p = new ∨ (p ≠ old ∧ s.reservedSlots p) at reserved
    rcases reserved with rfl | ⟨ho, hr⟩
    · exact ⟨by simp [stageMigration, Ne.symm different, free.1], free.2.2.1⟩
    · simpa [stageMigration, ho] using wf.reserved p hr

/-- Frozen commit batch derived directly from `StorageState` (`SubLevelStorageEngine.submit`). -/
structure FrozenBatch where
  gen : Nat
  payloads : Slot → Option (Entry (Option Payload))
  indices : Chunk → Option (Entry Index)

def freezeBatch (s : StorageState) : FrozenBatch :=
  { gen := s.currentGen
    payloads := s.overlayPayload
    indices := s.overlayIndex }

def batchPayloadWrite (s : StorageState) (b : FrozenBatch) (p : Slot) : Option Payload :=
  match b.payloads p with
  | some e => if s.durableGen < e.gen then e.value else none
  | none => none

def batchIndexTarget (s : StorageState) (b : FrozenBatch) (c : Chunk) : Index :=
  match b.indices c with
  | some e => if s.durableGen < e.gen then e.value else s.diskIndex c
  | none => s.diskIndex c

def partialBarrier1 (s : StorageState) (b : FrozenBatch) (flushed : Slot → Bool) : StorageState :=
  { s with diskPayload := fun p =>
      if flushed p then (batchPayloadWrite s b p).or (s.diskPayload p) else s.diskPayload p }

def fullBarrier1 (s : StorageState) (b : FrozenBatch) : StorageState :=
  partialBarrier1 s b (fun _ => true)

def partialBarrier2 (s1 s0 : StorageState) (b : FrozenBatch) (flushed : Chunk → Bool) :
    StorageState :=
  { s1 with diskIndex := fun c => if flushed c then batchIndexTarget s0 b c else s1.diskIndex c }

def commitBarrier2 (s1 s0 : StorageState) (b : FrozenBatch) : StorageState :=
  let idx := batchIndexTarget s0 b
  { s1 with durableGen := b.gen
            diskIndex := idx
            reservedSlots := fun p => s1.reservedSlots p ∧ ∀ c, ¬idx c p }

theorem partialBarrier1_preserves_well_formed (s : StorageState) (wf : WellFormedStorage s)
    (b : FrozenBatch) (flushed : Slot → Bool) :
    WellFormedStorage (partialBarrier1 s b flushed) := by
  refine ⟨?_, ?_, wf.retired, wf.reserved, wf.generation⟩
  · intro c p h
    have old := wf.disk c p h
    cases hf : flushed p <;> cases hv : batchPayloadWrite s b p <;>
      simp_all [partialBarrier1]
  · intro c p h
    have old := wf.overlay c p h
    cases e : s.overlayPayload p <;> cases hf : flushed p <;>
      cases hv : batchPayloadWrite s b p <;>
      simp_all [partialBarrier1, effectivePayload, read]

def reclaimable (s : StorageState) (p : Slot) : Prop :=
  (∃ gen ≤ s.durableGen, s.pendingReclaim p = some gen) ∧
  (∀ c, ¬s.diskIndex c p) ∧ ∀ c, ¬effectiveIndex s c p

noncomputable def barrier3 (s : StorageState) : StorageState := by
  classical
  exact { s with diskPayload := fun p => if reclaimable s p then none else s.diskPayload p,
                 pendingReclaim := fun p => if reclaimable s p then none else s.pendingReclaim p }

theorem barrier3_reclaim_preserves_well_formed (s : StorageState) (wf : WellFormedStorage s) :
    WellFormedStorage (barrier3 s) := by
  classical
  refine ⟨?_, ?_, ?_, ?_, wf.generation⟩
  · intro c p h
    have keep : ¬reclaimable s p := fun r => r.2.1 c h
    simpa [barrier3, keep] using wf.disk c p h
  · intro c p h
    have keep : ¬reclaimable s p := fun r => r.2.2 c h
    simpa [effectivePayload, barrier3, keep] using wf.overlay c p h
  · intro p pending
    by_cases r : reclaimable s p
    · simp [barrier3, r] at pending
    · exact wf.retired p (by simpa [barrier3, r] using pending)
  · intro p reserved
    obtain ⟨hn, hd⟩ := wf.reserved p reserved
    exact ⟨by simp [barrier3, hn], hd⟩

private noncomputable def evict (gen : Nat) (entry : Option (Entry α)) (disk : α) :
    Option (Entry α) := by
  classical
  exact entry.filter (fun e => decide (¬(e.gen ≤ gen ∧ e.value = disk)))

noncomputable def evictOverlay (s : StorageState) : StorageState :=
  { s with overlayPayload := fun p => evict s.durableGen (s.overlayPayload p) (s.diskPayload p),
           overlayIndex := fun c => evict s.durableGen (s.overlayIndex c) (s.diskIndex c) }

private theorem read_evict (disk : α) (entry : Option (Entry α)) (gen : Nat) :
    read (evict gen entry disk) disk = read entry disk := by
  classical
  cases entry with
  | none => rfl
  | some e =>
    by_cases written : e.gen ≤ gen ∧ e.value = disk
    all_goals simp [evict, Option.filter, written, read]

theorem evict_overlay_at_durable_gen_preserves_reads (s : StorageState) :
    (∀ p, effectivePayload (evictOverlay s) p = effectivePayload s p) ∧
    (∀ c, effectiveIndex (evictOverlay s) c = effectiveIndex s c) :=
  ⟨fun _ => read_evict .., fun _ => read_evict ..⟩

/-- Full two-barrier commit + overlay eviction + slot reclaim preserves `WellFormedStorage`
    and persists the exact `(ship, version)` payload for every indexed slot. -/
theorem commitFrozenBatch_exact_and_well_formed (s : StorageState) (wf : WellFormedStorage s)
    (hPayGen : ∀ p e, s.overlayPayload p = some e → s.durableGen < e.gen ∧ e.gen ≤ s.currentGen)
    (hIdxGen : ∀ c e, s.overlayIndex c = some e → s.durableGen < e.gen ∧ e.gen ≤ s.currentGen) :
    let b := freezeBatch s
    let s1 := fullBarrier1 s b
    let s2 := commitBarrier2 s1 s b
    let committed := barrier3 (evictOverlay s2)
    WellFormedStorage committed ∧
      (∀ c, committed.diskIndex c = effectiveIndex s c) ∧
      (∀ c, effectiveIndex committed c = effectiveIndex s c) ∧
      (∀ c p, effectiveIndex s c p → committed.diskPayload p = effectivePayload s p) := by
  classical
  dsimp only
  let b := freezeBatch s
  let s1 := fullBarrier1 s b
  let s2 := commitBarrier2 s1 s b
  have hIdxEq (c : Chunk) : batchIndexTarget s b c = effectiveIndex s c := by
    cases h : s.overlayIndex c with
    | none => simp [batchIndexTarget, b, freezeBatch, effectiveIndex, read, h]
    | some e =>
      have ⟨hlt, _⟩ := hIdxGen c e h
      simp [batchIndexTarget, b, freezeBatch, effectiveIndex, read, h, hlt]
  have hPayIndexed (c : Chunk) (p : Slot) (h : effectiveIndex s c p) :
      s1.diskPayload p = effectivePayload s p ∧ s1.diskPayload p ≠ none := by
    have hne := wf.overlay c p h
    cases hp : s.overlayPayload p with
    | none =>
      have heq : s1.diskPayload p = s.diskPayload p := by
        simp [s1, fullBarrier1, partialBarrier1, batchPayloadWrite, b, freezeBatch, hp]
      refine ⟨by simpa [effectivePayload, read, hp] using heq, ?_⟩
      simpa [effectivePayload, read, hp, heq] using hne
    | some e =>
      have ⟨hlt, _⟩ := hPayGen p e hp
      cases hv : e.value with
      | none => simp [effectivePayload, read, hp, hv] at hne
      | some data =>
        have heq : s1.diskPayload p = some data := by
          simp [s1, fullBarrier1, partialBarrier1, batchPayloadWrite, b, freezeBatch, hp, hlt, hv]
        exact ⟨by simpa [effectivePayload, read, hp, hv] using heq, by simp [heq]⟩
  have hVisS2 (c : Chunk) : effectiveIndex s2 c = effectiveIndex s c := by
    cases h : s.overlayIndex c with
    | none =>
      simpa [s2, commitBarrier2, s1, fullBarrier1, partialBarrier1, effectiveIndex, read, h]
        using hIdxEq c
    | some e =>
      simp [s2, commitBarrier2, s1, fullBarrier1, partialBarrier1, effectiveIndex, read, h]
  have wfS1 : WellFormedStorage s1 := partialBarrier1_preserves_well_formed s wf b (fun _ => true)
  have wfS2 : WellFormedStorage s2 := by
    refine ⟨?_, ?_, ?_, ?_, Nat.le_refl _⟩
    · intro c p h
      have heff : effectiveIndex s c p := by simpa [s2, commitBarrier2, hIdxEq c] using h
      exact (hPayIndexed c p heff).2
    · intro c p h
      exact wfS1.overlay c p (hVisS2 c ▸ h)
    · intro p hp c h
      exact wfS1.retired p hp c (hVisS2 c ▸ h)
    · intro p hr
      exact ⟨(wfS1.reserved p hr.1).1, hr.2⟩
  have wfEv : WellFormedStorage (evictOverlay s2) := by
    have ⟨hEvPay, hEvIdx⟩ := evict_overlay_at_durable_gen_preserves_reads s2
    refine ⟨wfS2.disk, ?_, ?_, wfS2.reserved, wfS2.generation⟩
    · intro c p h
      rw [hEvPay p]
      exact wfS2.overlay c p ((hEvIdx c).symm ▸ h)
    · intro p hp c h
      exact wfS2.retired p hp c ((hEvIdx c).symm ▸ h)
  have wfFinal : WellFormedStorage (barrier3 (evictOverlay s2)) :=
    barrier3_reclaim_preserves_well_formed (evictOverlay s2) wfEv
  refine ⟨wfFinal, ?_, ?_, ?_⟩
  · intro c
    simpa [barrier3, evictOverlay, s2, commitBarrier2] using hIdxEq c
  · intro c
    have ⟨_, hEvIdx⟩ := evict_overlay_at_durable_gen_preserves_reads s2
    calc
      effectiveIndex (barrier3 (evictOverlay s2)) c
          = effectiveIndex (evictOverlay s2) c := rfl
      _ = effectiveIndex s2 c := hEvIdx c
      _ = effectiveIndex s c := hVisS2 c
  · intro c p h
    have hDiskIdx : (evictOverlay s2).diskIndex c p := by
      simpa [evictOverlay, s2, commitBarrier2, hIdxEq c] using h
    have notRec : ¬reclaimable (evictOverlay s2) p := fun hr => hr.2.1 c hDiskIdx
    calc
      (barrier3 (evictOverlay s2)).diskPayload p
          = (evictOverlay s2).diskPayload p := by simp [barrier3, notRec]
      _ = s1.diskPayload p := rfl
      _ = effectivePayload s p := (hPayIndexed c p h).1

/-- End-to-end migration + two-barrier commit deriving overlay freshness internally without caller assumptions. -/
theorem stageMigration_then_commitFrozenBatch_endToEnd
    (s0 : StorageState) (wf0 : WellFormedStorage s0) (hEmpty0 : EmptyOverlay s0)
    (src dst : Chunk) (old new : Slot) (data : Payload)
    (owner : ∀ c, effectiveIndex s0 c old ↔ c = src) (free : fresh s0 new) :
    let staged := stageMigration s0 src dst old new data
    let b := freezeBatch staged
    let s1 := fullBarrier1 staged b
    let s2 := commitBarrier2 s1 staged b
    let committed := barrier3 (evictOverlay s2)
    WellFormedStorage committed ∧
      committed.diskPayload new = some data ∧
      committed.diskIndex dst new ∧
      ¬committed.diskIndex src old := by
  intro staged b s1 s2 committed
  have wfStaged := stage_migration_preserves_well_formed s0 wf0 src dst old new data owner free
  have freshStaged := stageMigration_preserves_overlayFresh s0 wf0
    (emptyOverlay_implies_overlayFresh s0 hEmpty0) src dst old new data
  obtain ⟨wfComm, hDiskIdx, _, hDiskPay⟩ :=
    commitFrozenBatch_exact_and_well_formed staged wfStaged freshStaged.1 freshStaged.2
  have different : old ≠ new := fun eq => free.2.2.2.1 src (eq ▸ (owner src).2 rfl)
  have hDstNew : effectiveIndex staged dst new := by
    simp [staged, stageMigration, effectiveIndex, read]
  have hNotSrcOld : ¬effectiveIndex staged src old := by
    by_cases hsd : src = dst
    · subst hsd; simp [staged, stageMigration, effectiveIndex, read, different]
    · simp [staged, stageMigration, effectiveIndex, read, hsd]
  refine ⟨wfComm, ?_, ?_, ?_⟩
  · dsimp only [committed, s2, s1, b]
    have hp := hDiskPay dst new hDstNew
    simpa [staged, stageMigration, effectivePayload, read] using hp
  · rw [hDiskIdx dst]; exact hDstNew
  · rw [hDiskIdx src]; exact hNotSrcOld

/--Rollback journal derived directly from a `FrozenBatch` write plan (`RollbackJournal`). -/
structure Journal where
  before : Chunk → Option Index
  allocated : Slot → Bool
  oldPayload : Slot → Option Payload
  oldSidecar : Slot → Option (Option Nat)

def captureBatch (old : StorageState) (oldSidecar : Slot → Option Nat) (b : FrozenBatch) : Journal :=
  let touchedSlot := fun p => (batchPayloadWrite old b p).isSome
  let touchedChunk := fun c =>
    match b.indices c with
    | some e => decide (old.durableGen < e.gen)
    | none => false
  { before := fun c => if touchedChunk c then some (old.diskIndex c) else none
    allocated := fun p => touchedSlot p && (old.diskPayload p).isNone
    oldPayload := fun p => if touchedSlot p then old.diskPayload p else none
    oldSidecar := fun p => if touchedSlot p then some (oldSidecar p) else none }

def undo (j : Journal) (disk : StorageState) : StorageState :=
  { disk with
    diskIndex := fun c => (j.before c).getD (disk.diskIndex c)
    diskPayload := fun p => if j.allocated p then none else (j.oldPayload p).or (disk.diskPayload p) }

def undoSidecars (j : Journal) (sidecars : Slot → Option Nat) (p : Slot) : Option Nat :=
  (j.oldSidecar p).getD (sidecars p)

def partialBarrier1Sidecars (old : StorageState) (sidecars : Slot → Option Nat) (b : FrozenBatch)
    (sidecarOf : Payload → Option Nat) (flushedSidecar : Slot → Bool) (p : Slot) : Option Nat :=
  if flushedSidecar p then
    match batchPayloadWrite old b p with
    | none => sidecars p
    | some payload => sidecarOf payload
  else sidecars p

theorem crash_during_barrier1_restores_exact_disk (old : StorageState)
    (sidecars : Slot → Option Nat) (b : FrozenBatch)
    (sidecarOf : Payload → Option Nat) (flushed flushedSidecar : Slot → Bool) :
    let j := captureBatch old sidecars b
    let restored := undo j (partialBarrier1 old b flushed)
    let writtenSidecars := partialBarrier1Sidecars old sidecars b sidecarOf flushedSidecar
    restored.diskIndex = old.diskIndex ∧
      restored.diskPayload = old.diskPayload ∧
      undoSidecars j writtenSidecars = sidecars := by
  refine ⟨?_, ?_, ?_⟩
  · funext c
    cases h : b.indices c with
    | none => simp [undo, captureBatch, partialBarrier1, h]
    | some e =>
      by_cases hg : old.durableGen < e.gen <;> simp [undo, captureBatch, partialBarrier1, h, hg]
  · funext p
    cases hw : batchPayloadWrite old b p with
    | none =>
      cases hf : flushed p <;> simp [undo, captureBatch, partialBarrier1, hw, hf]
    | some v =>
      cases ho : old.diskPayload p <;> cases hf : flushed p <;>
        simp [undo, captureBatch, partialBarrier1, hw, ho, hf]
  · funext p
    cases hw : batchPayloadWrite old b p with
    | none =>
      cases hfs : flushedSidecar p <;>
        simp [undoSidecars, captureBatch, partialBarrier1Sidecars, hw, hfs]
    | some v =>
      simp [undoSidecars, captureBatch, hw]

theorem crash_during_barrier2_restores_exact_disk (old : StorageState)
    (sidecars : Slot → Option Nat) (b : FrozenBatch) (flushedIdx : Chunk → Bool) :
    let j := captureBatch old sidecars b
    let restored := undo j (partialBarrier2 (fullBarrier1 old b) old b flushedIdx)
    restored.diskIndex = old.diskIndex ∧ restored.diskPayload = old.diskPayload := by
  constructor
  · funext c
    cases h : b.indices c with
    | none =>
      cases hf : flushedIdx c <;>
        simp [undo, captureBatch, partialBarrier2, fullBarrier1, partialBarrier1, batchIndexTarget, h, hf]
    | some e =>
      by_cases hg : old.durableGen < e.gen <;> cases hf : flushedIdx c <;>
        simp [undo, captureBatch, partialBarrier2, fullBarrier1, partialBarrier1, batchIndexTarget, h, hg, hf]
  · funext p
    cases hw : batchPayloadWrite old b p with
    | none =>
      simp [undo, captureBatch, partialBarrier2, fullBarrier1, partialBarrier1, hw]
    | some v =>
      cases ho : old.diskPayload p <;>
        simp [undo, captureBatch, partialBarrier2, fullBarrier1, partialBarrier1, hw, ho]

inductive JournalBootState where
  | recovered (disk : StorageState)
  | quarantined (untouchedDisk : StorageState)

def recoverJournalFile (quarantineExists : Bool) (activeJournal : Option (Journal × Bool))
    (disk : StorageState) : JournalBootState :=
  if quarantineExists then .quarantined disk
  else match activeJournal with
    | none => .recovered disk
    | some (j, crcValid) =>
      if crcValid then .recovered (undo j disk) else .quarantined disk

theorem damaged_journal_quarantines_without_mutating_sector_files
    (j : Journal) (disk : StorageState) :
    recoverJournalFile false (some (j, false)) disk = .quarantined disk ∧
      recoverJournalFile true (some (j, true)) disk = .quarantined disk := by
  simp [recoverJournalFile]

/-- Retried migration publication stamps the persisted snapshot digest rather than live edits
    (`HoldingMapEngine.Publication` / `finishPublications`). -/
structure HeldPublication where
  stagedObjId : Nat
  nextSlot : Slot
  stagedStamp : Nat

structure HeldSaveState where
  objId : Nat
  slot : Slot
  liveVersion : Nat
  staged : Slot → Option Nat
  disk : Slot → Option Nat
  cleanStamp : Option Nat
  pendingPub : Option HeldPublication

def stageHeldRelocation (st : HeldSaveState) (newSlot : Slot) : HeldSaveState :=
  { st with
    staged := fun p => if p = newSlot then some st.liveVersion else st.staged p
    pendingPub := some ⟨st.objId, newSlot, st.liveVersion⟩ }

def editHeldInMemory (st : HeldSaveState) (nextVersion : Nat) : HeldSaveState :=
  { st with liveVersion := nextVersion }

def finishHeldPublication (flushOk : Bool) (st : HeldSaveState) : Bool × HeldSaveState :=
  match st.pendingPub with
  | none => (true, st)
  | some pub =>
    if !flushOk then (false, st)
    else
      let disk' := fun p => (st.staged p).or (st.disk p)
      let stamp' := if st.objId == pub.stagedObjId then some pub.stagedStamp else none
      (true, { st with slot := pub.nextSlot, staged := fun _ => none, disk := disk',
                       cleanStamp := stamp', pendingPub := none })

def shouldSkipHeldWrite (st : HeldSaveState) : Bool :=
  match st.cleanStamp with
  | some s => s == st.liveVersion
  | none => false

def saveHeldInPlace (st : HeldSaveState) : HeldSaveState :=
  if shouldSkipHeldWrite st then st
  else
    { st with
      disk := fun p => if p = st.slot then some st.liveVersion else st.disk p
      cleanStamp := some st.liveVersion }

theorem retried_publication_never_skips_interim_edit
    (init : HeldSaveState) (newSlot : Slot) (v1 v2 : Nat)
    (hInitVer : init.liveVersion = v1) (hEdited : v1 ≠ v2) :
    let s1 := stageHeldRelocation init newSlot
    let (_, sFail) := finishHeldPublication false s1
    let sEdited := editHeldInMemory sFail v2
    let (ok, sPub) := finishHeldPublication true sEdited
    let sFinal := saveHeldInPlace sPub
    ok = true ∧
      sPub.cleanStamp = some v1 ∧
      sPub.disk newSlot = some v1 ∧
      shouldSkipHeldWrite sPub = false ∧
      sFinal.disk newSlot = some v2 ∧
      sFinal.cleanStamp = some v2 := by
  have hne : (v1 == v2) = false := beq_eq_false_iff_ne.mpr hEdited
  simp [stageHeldRelocation, finishHeldPublication, editHeldInMemory,
    shouldSkipHeldWrite, saveHeldInPlace, hInitVer, hne]

/-- Nested `stageChanges` transaction stack (`SubLevelStorageEngine.Changes`). -/
structure TxFrame where
  indices : Chunk → Option Index
  payloads : Slot → Option Payload
  retired : Slot → Bool
  reserved : Slot → Bool
  external : Slot → Bool

def emptyTxFrame : TxFrame :=
  { indices := fun _ => none
    payloads := fun _ => none
    retired := fun _ => false
    reserved := fun _ => false
    external := fun _ => false }

structure TxEngine where
  stack : List TxFrame
  stagedIndices : Chunk → Option Index
  stagedPayloads : Slot → Option (Option Payload)
  occupied : Slot → Bool
  owned : Slot → Bool
  shared : Slot → Bool

def stackHasPayload (frames : List TxFrame) (p : Slot) : Bool :=
  match frames with
  | [] => false
  | f :: rest =>
    match f.payloads p with
    | some _ => true
    | none => if f.retired p then false else stackHasPayload rest p

def beginTx (e : TxEngine) : TxEngine :=
  { e with stack := emptyTxFrame :: e.stack }

def txAllocate (e : TxEngine) (p : Slot) (data : Payload) (isExt : Bool) : TxEngine :=
  match e.stack with
  | [] =>
    { e with
      stagedPayloads := fun q => if q = p then some (some data) else e.stagedPayloads q
      occupied := fun q => if q = p then true else e.occupied q
      owned := fun q => if q = p then true else e.owned q
      shared := fun q => if q = p && isExt then true else e.shared q }
  | top :: rest =>
    let newlyShared := isExt && !e.shared p
    let top' : TxFrame :=
      { top with
        payloads := fun q => if q = p then some data else top.payloads q
        retired := fun q => if q = p then false else top.retired q
        reserved := fun q => if q = p then true else top.reserved q
        external := fun q => if q = p && newlyShared then true else top.external q }
    { e with
      stack := top' :: rest
      occupied := fun q => if q = p then true else e.occupied q
      shared := fun q => if q = p && isExt then true else e.shared q }

def txRetire (e : TxEngine) (p : Slot) : TxEngine :=
  match e.stack with
  | [] =>
    { e with
      stagedPayloads := fun q => if q = p then some none else e.stagedPayloads q
      occupied := fun q => if q = p then true else e.occupied q }
  | top :: rest =>
    let top' : TxFrame :=
      { top with
        payloads := fun q => if q = p then none else top.payloads q
        retired := fun q => if q = p then true else top.retired q }
    { e with stack := top' :: rest }

def mergeFrames (child parent : TxFrame) : TxFrame :=
  { indices := fun c => (child.indices c).or (parent.indices c)
    payloads := fun p =>
      match child.payloads p with
      | some d => some d
      | none => if child.retired p then none else parent.payloads p
    retired := fun p =>
      match child.payloads p with
      | some _ => false
      | none => child.retired p || parent.retired p
    reserved := fun p => child.reserved p || parent.reserved p
    external := fun p => child.external p || parent.external p }

def commitTx (e : TxEngine) : TxEngine :=
  match e.stack with
  | [] => e
  | [root] =>
    let transientRetire := fun p =>
      (root.payloads p).isNone && root.retired p && root.reserved p &&
        !e.owned p && (e.stagedPayloads p).isNone
    { stack := []
      stagedIndices := fun c => (root.indices c).or (e.stagedIndices c)
      stagedPayloads := fun p =>
        match root.payloads p with
        | some d => some (some d)
        | none =>
          if transientRetire p then e.stagedPayloads p
          else if root.retired p then some none
          else e.stagedPayloads p
      occupied := fun p =>
        if (root.payloads p).isSome then true
        else if transientRetire p then false
        else if root.retired p then true
        else e.occupied p
      owned := fun p => if (root.payloads p).isSome then true else e.owned p
      shared := fun p => if transientRetire p && root.external p then false else e.shared p }
  | child :: parent :: rest =>
    { e with stack := mergeFrames child parent :: rest }

def abortTx (e : TxEngine) : TxEngine :=
  match e.stack with
  | [] => e
  | top :: rest =>
    { e with
      stack := rest
      occupied := fun q =>
        if top.reserved q && !e.owned q && !stackHasPayload rest q && (e.stagedPayloads q).isNone then false
        else e.occupied q
      shared := fun q => if top.external q then false else e.shared q }

theorem nested_inner_commit_then_outer_abort_preserves_engine
    (e : TxEngine) (p1 p2 : Slot) (d1 d2 : Payload) (ext1 ext2 : Bool)
    (hFree1 : e.occupied p1 = false ∧ e.owned p1 = false ∧ e.shared p1 = false ∧
      stackHasPayload e.stack p1 = false ∧ e.stagedPayloads p1 = none)
    (hFree2 : e.occupied p2 = false ∧ e.owned p2 = false ∧ e.shared p2 = false ∧
      stackHasPayload e.stack p2 = false ∧ e.stagedPayloads p2 = none) :
    let e1 := beginTx e
    let e2 := beginTx e1
    let e3 := txAllocate e2 p1 d1 ext1
    let e4 := commitTx e3
    let e5 := txAllocate e4 p2 d2 ext2
    let e6 := abortTx e5
    e6 = e := by
  cases e with
  | mk stack stagedIndices stagedPayloads occupied owned shared =>
    rcases hFree1 with ⟨hOcc1, hOwn1, hSh1, hSt1, hSp1⟩
    rcases hFree2 with ⟨hOcc2, hOwn2, hSh2, hSt2, hSp2⟩
    simp only [beginTx, txAllocate, commitTx, abortTx, mergeFrames, emptyTxFrame]
    congr 1
    · funext q
      by_cases hq2 : q = p2 <;> by_cases hq1 : q = p1 <;>
        simp_all
    · funext q
      by_cases hq2 : q = p2 <;> by_cases hq1 : q = p1 <;> cases ext1 <;> cases ext2 <;>
        simp_all

theorem nested_inner_abort_commits_only_outer
    (e : TxEngine) (pOuter pInner : Slot) (dOuter dInner : Payload)
    (hEmptyStack : e.stack = [])
    (hDiff : pOuter ≠ pInner)
    (hInnerFree : e.occupied pInner = false ∧ e.owned pInner = false ∧
      e.shared pInner = false ∧ e.stagedPayloads pInner = none) :
    let e1 := txAllocate (beginTx e) pOuter dOuter false
    let e2 := abortTx (txAllocate (beginTx e1) pInner dInner true)
    let e3 := commitTx e2
    e3.stagedPayloads pOuter = some (some dOuter) ∧
      e3.stagedPayloads pInner = e.stagedPayloads pInner ∧
      e3.occupied pInner = false ∧
      e3.shared pInner = false := by
  rcases hInnerFree with ⟨hOcc, hOwn, hSh, hSp⟩
  have hNeSymm : pInner ≠ pOuter := Ne.symm hDiff
  simp [beginTx, txAllocate, abortTx, commitTx, emptyTxFrame, stackHasPayload,
    hEmptyStack, hNeSymm, hOcc, hOwn, hSh, hSp]

theorem txAllocate_then_txRetire_abort_or_commit_releases_slot
    (e : TxEngine) (p : Slot) (d : Payload) (isExt : Bool)
    (hEmptyStack : e.stack = [])
    (hFree : e.occupied p = false ∧ e.owned p = false ∧ e.shared p = false ∧
      e.stagedPayloads p = none) :
    let retiredTx := txRetire (txAllocate (beginTx e) p d isExt) p
    abortTx retiredTx = e ∧ commitTx retiredTx = e := by
  cases e with
  | mk stack stagedIndices stagedPayloads occupied owned shared =>
    dsimp at hEmptyStack hFree
    subst hEmptyStack
    rcases hFree with ⟨hOcc, hOwn, hSh, hSp⟩
    constructor
    · simp only [beginTx, txAllocate, txRetire, abortTx, emptyTxFrame, stackHasPayload]
      congr 1
      · funext q; by_cases hqp : q = p <;> simp_all
      · funext q; by_cases hqp : q = p <;> cases isExt <;> simp_all
    · simp only [beginTx, txAllocate, txRetire, commitTx, emptyTxFrame]
      congr 1
      · funext q; by_cases hqp : q = p <;> simp_all
      · funext q; by_cases hqp : q = p <;> simp_all
      · funext q; by_cases hqp : q = p <;> simp_all
      · funext q; by_cases hqp : q = p <;> cases isExt <;> simp_all

/-- Cross-region duplicate UUID alias scrubbing and tombstone retention (`drainDeletions`). -/
abbrev Region := Nat
abbrev RegionSlot := Region × Nat

structure MultiRegionState where
  owners : RegionSlot → Option Nat
  regionIndices : Region → List Nat
  corruptSlots : List RegionSlot
  tombstones : List Nat

def drainDeletionsStep (allScanned : Bool) (loaded : Region → Bool) (st : MultiRegionState) :
    MultiRegionState :=
  let shouldRetire := fun (r : Region) (s : Nat) =>
    loaded r &&
      !(st.corruptSlots.contains (r, s)) &&
      match st.owners (r, s) with
      | some id => st.tombstones.contains id
      | none => false
  let owners' := fun rs => if shouldRetire rs.1 rs.2 then none else st.owners rs
  let indices' := fun r =>
    if loaded r then (st.regionIndices r).filter (fun s => !shouldRetire r s)
    else st.regionIndices r
  let canClearTombstones := allScanned && st.corruptSlots.isEmpty
  { st with
    owners := owners'
    regionIndices := indices'
    tombstones := if canClearTombstones then [] else st.tombstones }

def readRegionMasked (st : MultiRegionState) (r : Region) : List Nat :=
  (st.regionIndices r).filter fun s =>
    match st.owners (r, s) with
    | some id => !st.tombstones.contains id
    | none => true

theorem partial_scan_retains_tombstones_and_masks_aliases
    (loaded : Region → Bool) (st : MultiRegionState) (r : Region) (s id : Nat)
    (hDead : id ∈ st.tombstones) (hAlias : st.owners (r, s) = some id) :
    let st' := drainDeletionsStep false loaded st
    id ∈ st'.tombstones ∧ s ∉ readRegionMasked st' r := by
  dsimp only
  constructor
  · simpa [drainDeletionsStep] using hDead
  · simp only [readRegionMasked, List.mem_filter]
    intro ⟨hMem, hKeep⟩
    have hContains : st.tombstones.contains id = true := List.contains_iff_mem.mpr hDead
    by_cases hLoad : loaded r <;> by_cases hCor : st.corruptSlots.contains (r, s) <;>
      simp_all [drainDeletionsStep]

theorem full_scan_scrubs_all_regions_before_clearing_tombstones
    (st : MultiRegionState) (r : Region) (s id : Nat)
    (hNoCorrupt : st.corruptSlots = [])
    (hDead : id ∈ st.tombstones)
    (hAlias : st.owners (r, s) = some id) :
    let st' := drainDeletionsStep true (fun _ => true) st
    st'.tombstones = [] ∧ st'.owners (r, s) = none ∧ s ∉ st'.regionIndices r := by
  refine ⟨by simp [drainDeletionsStep, hNoCorrupt], ?_, ?_⟩
  · simp [drainDeletionsStep, hNoCorrupt, hAlias, hDead]
  · simp [drainDeletionsStep, hNoCorrupt, hAlias, hDead]

theorem corrupt_slot_retains_tombstones_despite_full_region_scan
    (st : MultiRegionState) (rHealthy : Region) (sHealthy : Nat) (badSlot : RegionSlot) (id : Nat)
    (hCorrupt : badSlot ∈ st.corruptSlots)
    (hHealthyOk : (rHealthy, sHealthy) ∉ st.corruptSlots)
    (hDead : id ∈ st.tombstones)
    (hAlias : st.owners (rHealthy, sHealthy) = some id) :
    let st' := drainDeletionsStep true (fun _ => true) st
    id ∈ st'.tombstones ∧
      st'.owners (rHealthy, sHealthy) = none ∧
      sHealthy ∉ st'.regionIndices rHealthy := by
  have hNonEmpty : st.corruptSlots.isEmpty = false := by
    cases hc : st.corruptSlots with
    | nil => simp [hc] at hCorrupt
    | cons _ _ => rfl
  refine ⟨by simp [drainDeletionsStep, hNonEmpty, hDead], ?_, ?_⟩
  · simp [drainDeletionsStep, hHealthyOk, hAlias, hDead]
  · simp [drainDeletionsStep, hHealthyOk, hAlias, hDead]

/-- Five-state slot inspection vs full hydration (`SectorFileStore.inspect` vs `SubLevelCodec.fromData`). -/
inductive DiskSlot where
  | absent
  | unowned
  | corrupt
  | ownedInvalid (ship : Nat)
  | ownedValid (data : Payload)
  deriving DecidableEq

def inspectOwner (s : DiskSlot) : Except Unit (Option Nat) :=
  match s with
  | .absent => .ok none
  | .unowned => .ok none
  | .corrupt => .error ()
  | .ownedInvalid ship => .ok (some ship)
  | .ownedValid data => .ok (some data.ship)

def hydratePayload (s : DiskSlot) : Except Unit (Option Payload) :=
  match s with
  | .absent => .ok none
  | .unowned => .error ()
  | .corrupt => .error ()
  | .ownedInvalid _ => .error ()
  | .ownedValid data => .ok (some data)

def healIndex (slots : Slot → DiskSlot) (idx : Slot → Bool) (p : Slot) : Bool :=
  idx p && slots p != .absent

def needsHydrationRetry (slots : Slot → DiskSlot) (idx : Slot → Bool) (candidates : List Slot) :
    Bool :=
  candidates.any fun p =>
    idx p && match hydratePayload (slots p) with
      | .error () => true
      | .ok _ => false

def knownAbsentComplete (allRegionsScanned : Bool) (slots : Slot → DiskSlot)
    (allSlots : List Slot) (ship : Nat) : Bool :=
  allRegionsScanned && allSlots.all fun p =>
    match inspectOwner (slots p) with
    | .error () => false
    | .ok none => true
    | .ok (some owner) => owner != ship

def OccupiedUniverseComplete (slots : Slot → DiskSlot) (enumeratedSlots : List Slot) : Prop :=
  ∀ p : Slot, slots p ≠ .absent → p ∈ enumeratedSlots

theorem knownAbsentComplete_sound_over_all_slots
    (slots : Slot → DiskSlot) (enumeratedSlots : List Slot) (ship : Nat)
    (hComplete : OccupiedUniverseComplete slots enumeratedSlots)
    (hKnown : knownAbsentComplete true slots enumeratedSlots ship = true) :
    ∀ p : Slot, slots p ≠ .corrupt ∧ inspectOwner (slots p) ≠ .ok (some ship) := by
  intro p
  by_cases hAbs : slots p = .absent
  · simp [hAbs, inspectOwner]
  · have hMem := hComplete p hAbs
    simp only [knownAbsentComplete, Bool.true_and, List.all_eq_true] at hKnown
    have hp := hKnown p hMem
    cases hs : slots p <;> simp_all [inspectOwner, bne_iff_ne]

theorem occupied_owner_never_reported_absent
    (slots : Slot → DiskSlot) (enumeratedSlots : List Slot) (p : Slot) (d : Payload)
    (hComplete : OccupiedUniverseComplete slots enumeratedSlots)
    (hPresent : slots p = .ownedValid d) :
    knownAbsentComplete true slots enumeratedSlots d.ship = false := by
  cases hk : knownAbsentComplete true slots enumeratedSlots d.ship with
  | false => rfl
  | true =>
    have hNot := (knownAbsentComplete_sound_over_all_slots slots enumeratedSlots d.ship hComplete hk p).2
    exact False.elim (hNot (by simp [hPresent, inspectOwner]))

theorem ownedInvalid_schedules_retry_without_blocking_other_knownAbsent
    (slots : Slot → DiskSlot) (idx : Slot → Bool) (allSlots : List Slot)
    (badSlot : Slot) (shipY shipX : Nat)
    (hInUniv : badSlot ∈ allSlots)
    (hIndexed : idx badSlot = true)
    (hBad : slots badSlot = .ownedInvalid shipY)
    (hNoCorrupt : ∀ p ∈ allSlots, slots p ≠ .corrupt)
    (hNotX : ∀ p ∈ allSlots, inspectOwner (slots p) ≠ .ok (some shipX)) :
    inspectOwner (slots badSlot) = .ok (some shipY) ∧
      hydratePayload (slots badSlot) = .error () ∧
      needsHydrationRetry slots idx allSlots = true ∧
      knownAbsentComplete true slots allSlots shipY = false ∧
      knownAbsentComplete true slots allSlots shipX = true := by
  refine ⟨by simp [inspectOwner, hBad], by simp [hydratePayload, hBad], ?_, ?_, ?_⟩
  · simp only [needsHydrationRetry, List.any_eq_true]
    exact ⟨badSlot, hInUniv, by simp [hIndexed, hBad, hydratePayload]⟩
  · simp only [knownAbsentComplete, Bool.true_and, List.all_eq_false]
    exact ⟨badSlot, hInUniv, by simp [hBad, inspectOwner]⟩
  · simp only [knownAbsentComplete, Bool.true_and, List.all_eq_true]
    intro p hp
    have hc := hNoCorrupt p hp
    have hx := hNotX p hp
    cases hs : slots p <;> simp_all [inspectOwner, bne_iff_ne, Ne.symm]

theorem incomplete_scan_blocks_knownAbsent (slots : Slot → DiskSlot)
    (allSlots : List Slot) (ship : Nat) :
    knownAbsentComplete false slots allSlots ship = false := rfl

theorem dangling_slot_heals_without_retry (slots : Slot → DiskSlot) (idx : Slot → Bool)
    (allSlots : List Slot) (ship : Nat)
    (hClean : ∀ p ∈ allSlots, slots p = .absent ∨ ∃ d, slots p = .ownedValid d ∧ d.ship ≠ ship) :
    needsHydrationRetry slots idx allSlots = false ∧
      knownAbsentComplete true slots allSlots ship = true ∧
      (∀ p, slots p = .absent → healIndex slots idx p = false) ∧
      (∀ p data, slots p = .ownedValid data → healIndex slots idx p = idx p) := by
  refine ⟨?_, ?_, fun p hs => by simp [healIndex, hs], fun p d hs => by simp [healIndex, hs]⟩
  · simp only [needsHydrationRetry, List.any_eq_false]
    intro p hp
    rcases hClean p hp with hs | ⟨d, hs, _⟩ <;> simp [hs, hydratePayload]
  · simp only [knownAbsentComplete, Bool.true_and, List.all_eq_true]
    intro p hp
    rcases hClean p hp with hs | ⟨d, hs, hne⟩
    · simp [hs, inspectOwner]
    · simp [hs, inspectOwner, bne_iff_ne, hne]

/-- Four-way slot reclaim derived from exact pointer references vs physical region-slot aliases (`HoldingMapEngine.reclaim`). -/
abbrev GlobalPtr := Chunk × RegionSlot

inductive ReclaimOutcome where
  | reclaimed
  | aliasPreserved
  | ioFailed
  | stillReferenced
  | deferredUnreadable
  deriving DecidableEq

structure ReclaimStepResult where
  keepQueuedDeletion : Bool
  keepPendingReclaim : Bool
  retainChunkDirty : Bool
  wipePhysicalSlot : Bool
  deriving DecidableEq

def evaluateReclaimPointer
    (liveOrHeldRefs : GlobalPtr → Bool)
    (indexReadOk : Chunk → Bool)
    (remainingIndexPointers : List GlobalPtr)
    (wipeDiskOk : RegionSlot → Bool)
    (ptr : GlobalPtr) : ReclaimOutcome × ReclaimStepResult :=
  if liveOrHeldRefs ptr then
    (.stillReferenced, ⟨true, false, false, false⟩)
  else if !indexReadOk ptr.1 then
    (.deferredUnreadable, ⟨true, false, true, false⟩)
  else
    let slotAliased := remainingIndexPointers.any (fun other => other.2 == ptr.2)
    if slotAliased then
      (.aliasPreserved, ⟨false, false, false, false⟩)
    else if wipeDiskOk ptr.2 then
      (.reclaimed, ⟨false, false, false, true⟩)
    else
      (.ioFailed, ⟨false, true, false, true⟩)

theorem reclaim_distinguishes_exact_ref_from_physical_slot_alias
    (liveOrHeldRefs : GlobalPtr → Bool)
    (indexReadOk : Chunk → Bool)
    (wipeDiskOk : RegionSlot → Bool)
    (c1 c2 : Chunk) (rs : RegionSlot) (_hDiffChunk : c1 ≠ c2)
    (hNotExact : liveOrHeldRefs (c1, rs) = false)
    (hIdxOk : indexReadOk c1 = true) :
    -- Cross-chunk physical slot alias `(c2, rs)` scrubs `(c1, rs)` from queued/pending WITHOUT wiping physical slot `rs`
    evaluateReclaimPointer liveOrHeldRefs indexReadOk [(c2, rs)] wipeDiskOk (c1, rs) =
      (.aliasPreserved, ⟨false, false, false, false⟩) ∧
    -- Without any remaining physical slot alias, physical slot `rs` is wiped (or kept in `pendingSlotReclaims` on I/O failure)
    evaluateReclaimPointer liveOrHeldRefs indexReadOk [] (fun _ => true) (c1, rs) =
      (.reclaimed, ⟨false, false, false, true⟩) ∧
    evaluateReclaimPointer liveOrHeldRefs indexReadOk [] (fun _ => false) (c1, rs) =
      (.ioFailed, ⟨false, true, false, true⟩) ∧
    -- Unreadable chunk index defers in `queuedDeletion` and retains chunk dirty
    evaluateReclaimPointer liveOrHeldRefs (fun _ => false) [] wipeDiskOk (c1, rs) =
      (.deferredUnreadable, ⟨true, false, true, false⟩) ∧
    -- Exact live/held reference stays in `queuedDeletion` untouched
    evaluateReclaimPointer (fun _ => true) indexReadOk [] wipeDiskOk (c1, rs) =
      (.stillReferenced, ⟨true, false, false, false⟩) := by
  refine ⟨?_, ?_, ?_, ?_, ?_⟩ <;>
    simp [evaluateReclaimPointer, hNotExact, hIdxOk]

/-- Whole-batch migration dependency failure vs non-migration chunk isolation (`HoldingMapEngine.save`),
    distinguishing untouched chunks from explicit empty-index clears (`stage(pos, null)`). -/
inductive StagedIndexOp where
  | untouched
  | clearEmpty
  | writeIndex (idx : Nat)
  deriving DecidableEq

def applyStagedIndexOp (op : StagedIndexOp) (prior : Option Nat) : Option Nat :=
  match op with
  | .untouched => prior
  | .clearEmpty => none
  | .writeIndex idx => some idx

def commitSaveBatch (chunks : List Chunk) (requiredByMove indexHealthy : Chunk → Bool)
    (detachOk : Bool) (prior : Chunk → Option Nat) (staged : Chunk → StagedIndexOp) :
    Bool × (Chunk → Option Nat) × (Chunk → Bool) :=
  let moveOk := detachOk && chunks.all (fun c => !requiredByMove c || indexHealthy c)
  if !moveOk then
    (false, prior, fun _ => true)
  else
    (true,
      fun c => if indexHealthy c then applyStagedIndexOp (staged c) (prior c) else prior c,
      fun c => !indexHealthy c)

theorem migration_failure_aborts_whole_batch_else_isolates_non_migration
    (chunks : List Chunk) (requiredByMove indexHealthy : Chunk → Bool)
    (detachOk : Bool) (prior : Chunk → Option Nat) (staged : Chunk → StagedIndexOp) :
    (detachOk = false →
      (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).1 = false ∧
      (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.1 = prior) ∧
    (∀ bad ∈ chunks, requiredByMove bad = true → indexHealthy bad = false →
      (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).1 = false ∧
      (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.1 = prior) ∧
    (detachOk = true → (∀ c ∈ chunks, requiredByMove c = true → indexHealthy c = true) →
      ∀ c, (indexHealthy c = true →
          (staged c = .untouched →
            (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.1 c = prior c) ∧
          (staged c = .clearEmpty →
            (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.1 c = none) ∧
          (∀ slot, staged c = .writeIndex slot →
            (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.1 c = some slot)) ∧
        (indexHealthy c = false →
          (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.1 c = prior c ∧
          (commitSaveBatch chunks requiredByMove indexHealthy detachOk prior staged).2.2 c = true)) := by
  refine ⟨?_, ?_, ?_⟩
  · intro hDetFail
    simp [commitSaveBatch, hDetFail]
  · intro bad hMem hReq hBad
    have hAllFalse : (chunks.all fun c => !requiredByMove c || indexHealthy c) = false := by
      rw [List.all_eq_false]
      exact ⟨bad, hMem, by simp [hReq, hBad]⟩
    simp [commitSaveBatch, hAllFalse]
  · intro hDetOk hMovesOk c
    have hAllTrue : (chunks.all fun k => !requiredByMove k || indexHealthy k) = true := by
      rw [List.all_eq_true]
      intro k hk
      cases hr : requiredByMove k
      · simp
      · simp [hMovesOk k hk hr]
    constructor
    · intro hOk
      refine ⟨fun hUn => ?_, fun hClr => ?_, fun slot hWr => ?_⟩
      · simp [commitSaveBatch, applyStagedIndexOp, hDetOk, hAllTrue, hOk, hUn]
      · simp [commitSaveBatch, applyStagedIndexOp, hDetOk, hAllTrue, hOk, hClr]
      · simp [commitSaveBatch, applyStagedIndexOp, hDetOk, hAllTrue, hOk, hWr]
    · intro hFail
      simp [commitSaveBatch, hDetOk, hAllTrue, hFail]

/-- `ServerLevelSaveMixin` + `AsyncSaveScope` commit-mode derivation and restoration. -/
inductive CommitMode where
  | asyncSubmit
  | syncFlush
  deriving DecidableEq

def enterSaveScope (prev : Option Bool) (flush : Bool) : Option Bool × Option Bool :=
  (prev, some (!flush))

def exitSaveScope (saved : Option Bool) : Option Bool := saved

def selectCommitMode (scope : Option Bool) (hasPublications hasUnreclaimed : Bool) : CommitMode :=
  if hasPublications then .syncFlush
  else if scope == some true && !hasUnreclaimed then .asyncSubmit
  else .syncFlush

theorem save_scope_derives_mode_and_restores_on_exit (prev : Option Bool) :
    let (tokAsync, activeAsync) := enterSaveScope prev false
    let (tokSync, activeSync) := enterSaveScope prev true
    selectCommitMode activeAsync false false = .asyncSubmit ∧
      selectCommitMode activeSync false false = .syncFlush ∧
      selectCommitMode activeAsync true false = .syncFlush ∧
      exitSaveScope tokAsync = prev ∧
      exitSaveScope tokSync = prev := by
  exact ⟨rfl, rfl, rfl, rfl, rfl⟩

end SableBetterTpsVerify.Storage

namespace SableBetterTpsVerify.Sectors

structure Span where
  start : Nat
  len : Nat
  deriving DecidableEq

def contains (s : Span) (b : Nat) := s.start ≤ b ∧ b < s.start + s.len
instance (s : Span) (b : Nat) : Decidable (contains s b) := inferInstanceAs (Decidable (_ ∧ _))

def spansDisjoint (s t : Span) := ∀ b, contains s b → ¬contains t b

def freeRange (s : Span) (used : Nat → Bool) := ∀ b, contains s b → used b = false

theorem allocate_preserves_disjoint (header : Nat) (s : Span) (spans : List Span)
    (used : Nat → Bool) (positive : 0 < s.len) (above : header ≤ s.start)
    (valid : ∀ t ∈ spans, 0 < t.len ∧ header ≤ t.start)
    (occupied : ∀ t ∈ spans, ∀ b, contains t b → used b = true)
    (apart : spans.Pairwise spansDisjoint) (free : freeRange s used) :
    (∀ t ∈ s :: spans, 0 < t.len ∧ header ≤ t.start) ∧ (s :: spans).Pairwise spansDisjoint := by
  constructor
  · intro t ht
    rcases List.mem_cons.mp ht with rfl | h
    · exact ⟨positive, above⟩
    · exact valid t h
  · apply List.pairwise_cons.mpr
    refine ⟨?_, apart⟩
    intro t ht b hs hb
    have := free b hs
    simp_all [occupied t ht b hb]

def allocate (s : Span) (used : Nat → Bool) := fun b => if contains s b then true else used b
def rollbackSpan (s : Span) (used : Nat → Bool) := fun b => if contains s b then false else used b

theorem failed_write_rollback_exact (s : Span) (used : Nat → Bool) (free : freeRange s used)
    (b : Nat) : rollbackSpan s (allocate s used) b = used b := by
  by_cases h : contains s b
  · simp [rollbackSpan, h, free b h]
  · simp [rollbackSpan, allocate, h]

/-- BitSet-equivalent first-fit sector allocator scanning above `headerSectors` (`SectorFileStore.write`). -/
def selectSectorSpan (headerSectors maxSteps count : Nat)
    (diskLive pendingReclaim batchReserved : Nat → Bool) : Option Span :=
  if count == 0 then none
  else
    let used := fun b => diskLive b || pendingReclaim b || batchReserved b
    let starts := (List.range maxSteps).map (fun step => headerSectors + step)
    (starts.find? fun start =>
      (List.range count).all fun off => !(used (start + off))).map (fun start => ⟨start, count⟩)

theorem selectSectorSpan_sound_and_cow (headerSectors maxSteps count : Nat)
    (diskLive pendingReclaim batchReserved : Nat → Bool) (chosen oldSpan : Span)
    (hSelected : selectSectorSpan headerSectors maxSteps count diskLive pendingReclaim batchReserved = some chosen)
    (hOldPos : 0 < oldSpan.len)
    (hOldLive : ∀ b, contains oldSpan b → diskLive b = true) :
    0 < chosen.len ∧
      chosen.len = count ∧
      headerSectors ≤ chosen.start ∧
      (∀ b, contains chosen b →
        diskLive b = false ∧ pendingReclaim b = false ∧ batchReserved b = false) ∧
      spansDisjoint chosen oldSpan ∧
      chosen.start ≠ oldSpan.start := by
  unfold selectSectorSpan at hSelected
  cases hc : count == 0
  · simp only [hc, Bool.false_eq_true, ↓reduceIte] at hSelected
    let used := fun b => diskLive b || pendingReclaim b || batchReserved b
    let starts := (List.range maxSteps).map (fun step => headerSectors + step)
    let pred := fun start => (List.range count).all fun off => !(used (start + off))
    cases hFind : starts.find? pred with
    | none =>
      change Option.map (fun start => ⟨start, count⟩) (starts.find? pred) = some chosen at hSelected
      rw [hFind] at hSelected
      simp at hSelected
    | some start =>
      change Option.map (fun s => ⟨s, count⟩) (starts.find? pred) = some chosen at hSelected
      rw [hFind] at hSelected
      simp only [Option.map_some, Option.some.injEq] at hSelected
      subst hSelected
      have hPos : 0 < count := Nat.pos_of_ne_zero (beq_eq_false_iff_ne.mp hc)
      have hPred := List.find?_some hFind
      have hMem := List.mem_of_find?_eq_some hFind
      rcases List.mem_map.mp hMem with ⟨step, _, rfl⟩
      dsimp only [pred, used] at hPred
      simp only [List.all_eq_true, List.mem_range, Bool.not_eq_true', Bool.or_eq_false_iff] at hPred
      have hFree (b : Nat) (hb : contains ⟨headerSectors + step, count⟩ b) :
          diskLive b = false ∧ pendingReclaim b = false ∧ batchReserved b = false := by
        have hoff : b - (headerSectors + step) < count := by
          dsimp [contains] at hb
          omega
        have heq : headerSectors + step + (b - (headerSectors + step)) = b := by
          dsimp [contains] at hb
          omega
        obtain ⟨⟨hd, hp⟩, hr⟩ := hPred (b - (headerSectors + step)) hoff
        exact ⟨heq ▸ hd, heq ▸ hp, heq ▸ hr⟩
      have hDisj : spansDisjoint ⟨headerSectors + step, count⟩ oldSpan := by
        intro b hb hOld
        have hd := (hFree b hb).1
        have hl := hOldLive b hOld
        rw [hd] at hl
        exact Bool.noConfusion hl
      refine ⟨hPos, rfl, Nat.le_add_right _ _, hFree, hDisj, ?_⟩
      intro hSameStart
      dsimp at hSameStart
      have hbChosen : contains ⟨headerSectors + step, count⟩ (headerSectors + step) := by
        dsimp [contains]
        omega
      have hbOld : contains oldSpan (headerSectors + step) := by
        dsimp [contains]
        omega
      exact hDisj (headerSectors + step) hbChosen hbOld
  · simp [hc] at hSelected

/-- 32-bit packed header word `(start <<< 8) ||| count` (`SectorFileStore.write` / `span`). -/
def packSectorWord32 (start count : BitVec 32) : BitVec 32 :=
  (start <<< 8) ||| count

def unpackSectorWord32 (word : BitVec 32) : BitVec 32 × BitVec 32 :=
  (word >>> 8, word &&& 0xFF#32)

def selectBoundedSectorWord (headerSectors maxSteps count : Nat)
    (diskLive pendingReclaim batchReserved : Nat → Bool) : Option (Span × BitVec 32) :=
  if count == 0 || 255 < count then none
  else
    match selectSectorSpan headerSectors maxSteps count diskLive pendingReclaim batchReserved with
    | none => none
    | some sp =>
      if sp.start < headerSectors || 0xFFFFFF < sp.start then none
      else some (sp, packSectorWord32 (BitVec.ofNat 32 sp.start) (BitVec.ofNat 32 sp.len))

theorem packSectorWord32_roundtrip_and_nonzero (start count : Nat)
    (hStartPos : 1 ≤ start) (hStartMax : start ≤ 0xFFFFFF)
    (hCountPos : 1 ≤ count) (hCountMax : count ≤ 255) :
    let w := packSectorWord32 (BitVec.ofNat 32 start) (BitVec.ofNat 32 count)
    w ≠ 0#32 ∧
      (unpackSectorWord32 w).1.toNat = start ∧
      (unpackSectorWord32 w).2.toNat = count := by
  dsimp only [packSectorWord32, unpackSectorWord32]
  have handZero : ((BitVec.ofNat 32 start) <<< 8) &&& (BitVec.ofNat 32 count) = 0#32 := by
    ext i hi
    simp only [← BitVec.getLsbD_eq_getElem, BitVec.getLsbD_and, BitVec.getLsbD_shiftLeft,
      BitVec.getLsbD_zero]
    by_cases hi8 : i < 8
    · simp [hi8]
    · have hPow : count < 2 ^ i := by
        have h256 : count < 2 ^ 8 := by omega
        exact Nat.lt_of_lt_of_le h256 (Nat.pow_le_pow_right (by omega) (by omega))
      have hMod : count % 4294967296 = count := by omega
      have hBit : (BitVec.ofNat 32 count).getLsbD i = false := by
        simp [BitVec.getLsbD, hMod, Nat.testBit_lt_two_pow hPow]
      simp [hBit]
  rw [← BitVec.add_eq_or_of_and_eq_zero _ _ handZero]
  have hsum : ((BitVec.ofNat 32 start <<< 8) + BitVec.ofNat 32 count).toNat = start * 256 + count := by
    simp only [BitVec.toNat_add, BitVec.toNat_shiftLeft, BitVec.toNat_ofNat, Nat.shiftLeft_eq]
    omega
  refine ⟨?_, ?_, ?_⟩
  · intro hzero
    have hz := congrArg BitVec.toNat hzero
    rw [hsum] at hz
    simp at hz
    omega
  · rw [BitVec.toNat_ushiftRight, hsum, Nat.shiftRight_eq_div_pow]
    omega
  · rw [BitVec.toNat_and, hsum, show (0xFF#32).toNat = 2 ^ 8 - 1 from rfl, Nat.and_two_pow_sub_one_eq_mod]
    omega

theorem selectBoundedSectorWord_sound (headerSectors maxSteps count : Nat)
    (diskLive pendingReclaim batchReserved : Nat → Bool)
    (chosen : Span) (word : BitVec 32) (hHeaderPos : 1 ≤ headerSectors)
    (hSel : selectBoundedSectorWord headerSectors maxSteps count diskLive pendingReclaim batchReserved = some (chosen, word)) :
    1 ≤ chosen.start ∧ chosen.start ≤ 0xFFFFFF ∧
      1 ≤ chosen.len ∧ chosen.len ≤ 255 ∧
      word ≠ 0#32 ∧
      (unpackSectorWord32 word).1.toNat = chosen.start ∧
      (unpackSectorWord32 word).2.toNat = chosen.len := by
  unfold selectBoundedSectorWord at hSel
  by_cases hcBad : (count == 0 || 255 < count) = true
  · simp [hcBad] at hSel
  · simp only [hcBad, Bool.false_eq_true, ↓reduceIte] at hSel
    cases hSpan : selectSectorSpan headerSectors maxSteps count diskLive pendingReclaim batchReserved with
    | none => simp [hSpan] at hSel
    | some sp =>
      rw [hSpan] at hSel
      by_cases hSpBad : (sp.start < headerSectors || 0xFFFFFF < sp.start) = true
      · simp [hSpBad] at hSel
      · simp only [hSpBad, Bool.false_eq_true, ↓reduceIte, Option.some.injEq, Prod.mk.injEq] at hSel
        rcases hSel with ⟨rfl, rfl⟩
        have dummyOld : Span := ⟨0, 1⟩
        have hLenEq : sp.len = count := by
          unfold selectSectorSpan at hSpan
          cases h0 : count == 0
          · simp only [h0, Bool.false_eq_true, ↓reduceIte] at hSpan
            cases hf : ((List.range maxSteps).map (fun step => headerSectors + step)).find?
                (fun start => (List.range count).all fun off =>
                  !(diskLive (start + off) || pendingReclaim (start + off) || batchReserved (start + off))) with
            | none => rw [hf] at hSpan; simp at hSpan
            | some st => rw [hf] at hSpan; simp at hSpan; exact hSpan.symm ▸ rfl
          · simp [h0] at hSpan
        simp only [Bool.or_eq_true, beq_iff_eq, decide_eq_true_eq, not_or] at hcBad hSpBad
        have hStartPos : 1 ≤ sp.start := by omega
        have hStartMax : sp.start ≤ 0xFFFFFF := by omega
        have hLenPos : 1 ≤ sp.len := by omega
        have hLenMax : sp.len ≤ 255 := by omega
        obtain ⟨hwNe, hu1, hu2⟩ :=
          packSectorWord32_roundtrip_and_nonzero sp.start sp.len hStartPos hStartMax hLenPos hLenMax
        exact ⟨hStartPos, hStartMax, hLenPos, hLenMax, hwNe, hu1, hu2⟩

end SableBetterTpsVerify.Sectors

namespace SableBetterTpsVerify.Lifecycle

inductive Disposition where
  | DeleteSlot
  | PreservePriorSlot
  | Save
  deriving DecidableEq

/-- `SubLevelCodec.snapshot` checks `isRemoved` then `hasBlocks(plot)` before consulting any cached center. -/
def snapshotDisposition (removed hasBlocks _hasCachedCenter : Bool) : Disposition :=
  if removed then .DeleteSlot
  else if !hasBlocks then .PreservePriorSlot
  else .Save

def toDataHasRotationPoint (_hasBlocks _hasCachedCenter : Bool) : Bool := true

def committedPointer (action : Disposition) (prior : Option Nat) (written : Option Nat) : Option Nat :=
  match action with
  | .DeleteSlot => none
  | .PreservePriorSlot => prior
  | .Save => written.or prior

def discardShell (removed hasBlocks _hasCachedCenter : Bool) (prior : Option Nat) : Bool :=
  !removed && !hasBlocks && prior.isNone

inductive PostLoadOutcome where
  | Loaded
  | ConfirmedEmptyRetire
  | FailedPreserveSlot
  deriving DecidableEq

def postLoadDisposition (validMetadata hasBlocks : Bool) : PostLoadOutcome :=
  if !validMetadata then .FailedPreserveSlot
  else if !hasBlocks then .ConfirmedEmptyRetire
  else .Loaded

theorem empty_plot_with_stale_center_never_overwrites_prior
    (hasCachedCenter : Bool) (prior written : Option Nat) :
    snapshotDisposition false false hasCachedCenter = .PreservePriorSlot ∧
      committedPointer (snapshotDisposition false false hasCachedCenter) prior written = prior ∧
      discardShell false false hasCachedCenter prior = prior.isNone ∧
      toDataHasRotationPoint false hasCachedCenter = true := by
  simp [snapshotDisposition, committedPointer, discardShell, toDataHasRotationPoint]

theorem removed_and_populated_dispositions_sound
    (hasBlocks hasCachedCenter : Bool) (prior : Option Nat) (slot : Nat) :
    snapshotDisposition true hasBlocks hasCachedCenter = .DeleteSlot ∧
      committedPointer (snapshotDisposition true hasBlocks hasCachedCenter) prior (some slot) = none ∧
      committedPointer (snapshotDisposition false true hasCachedCenter) prior none = prior ∧
      committedPointer (snapshotDisposition false true hasCachedCenter) prior (some slot) = some slot ∧
      postLoadDisposition true false = .ConfirmedEmptyRetire ∧
      postLoadDisposition false false = .FailedPreserveSlot := by
  simp [snapshotDisposition, committedPointer, postLoadDisposition]

end SableBetterTpsVerify.Lifecycle

namespace SableBetterTpsVerify.Promoter

/-- Finite directed dependency graph traversal (`HoldingPromoter.takeGroup`). -/
def bfsClosure (fuel : Nat) (deps : Nat → List Nat) (frontier visited : List Nat) : List Nat :=
  match fuel with
  | 0 => visited
  | fuel' + 1 =>
    match frontier with
    | [] => visited
    | cur :: rest =>
      if visited.contains cur then
        bfsClosure fuel' deps rest visited
      else
        let nextDeps := (deps cur).filter (fun d => d != cur && !visited.contains d)
        bfsClosure fuel' deps (rest ++ nextDeps) (visited ++ [cur])

def takeGroupClosure (allNodes : List Nat) (deps : Nat → List Nat) (root : Nat) : List Nat :=
  bfsClosure (allNodes.foldl (fun acc u => acc + 1 + (deps u).length) 2) deps [root] []

private theorem nodup_append_singleton {xs : List Nat} {x : Nat}
    (hnd : xs.Nodup) (hnot : xs.contains x = false) : (xs ++ [x]).Nodup := by
  have hmem : x ∉ xs := fun hm => by
    rw [List.contains_iff_mem.mpr hm] at hnot
    exact Bool.noConfusion hnot
  rw [List.nodup_append]
  refine ⟨hnd, by simp, ?_⟩
  intro a ha b hb hab
  subst hab
  simp only [List.mem_singleton] at hb
  subst hb
  exact hmem ha

private theorem bfsClosure_nodup_and_superset (fuel : Nat) (deps : Nat → List Nat)
    (frontier visited : List Nat) (hnd : visited.Nodup) :
    (bfsClosure fuel deps frontier visited).Nodup ∧
      ∀ v ∈ visited, v ∈ bfsClosure fuel deps frontier visited := by
  induction fuel generalizing frontier visited with
  | zero => exact ⟨hnd, fun _ h => h⟩
  | succ fuel' ih =>
    cases frontier with
    | nil => exact ⟨hnd, fun _ h => h⟩
    | cons cur rest =>
      simp only [bfsClosure]
      cases hc : visited.contains cur
      · simp only [Bool.false_eq_true, ↓reduceIte]
        have hnd' := nodup_append_singleton hnd hc
        obtain ⟨hResNd, hSub⟩ :=
          ih (rest ++ (deps cur).filter (fun d => d != cur && !visited.contains d))
            (visited ++ [cur]) hnd'
        exact ⟨hResNd, fun v hv => hSub v (List.mem_append_left [cur] hv)⟩
      · simp only [↓reduceIte]
        exact ih rest visited hnd

theorem takeGroupClosure_nodup_and_contains_root (allNodes : List Nat)
    (deps : Nat → List Nat) (root : Nat) :
    (takeGroupClosure allNodes deps root).Nodup ∧
      root ∈ takeGroupClosure allNodes deps root := by
  unfold takeGroupClosure
  have hGe : ∃ k, allNodes.foldl (fun acc u => acc + 1 + (deps u).length) 2 = k + 1 := by
    have hPos : 0 < allNodes.foldl (fun acc u => acc + 1 + (deps u).length) 2 := by
      suffices ∀ (xs : List Nat) acc, 0 < acc →
          0 < xs.foldl (fun a u => a + 1 + (deps u).length) acc from
        this allNodes 2 (by omega)
      intro xs
      induction xs with
      | nil => intro acc h; exact h
      | cons u rest ih =>
        intro acc _
        exact ih (acc + 1 + (deps u).length) (by omega)
    exact ⟨allNodes.foldl (fun acc u => acc + 1 + (deps u).length) 2 - 1, by omega⟩
  rcases hGe with ⟨k, hk⟩
  rw [hk]
  unfold bfsClosure
  simp only [List.contains, List.elem, List.nil_append]
  have hnd1 : ([root] : List Nat).Nodup := by simp
  obtain ⟨hResNd, hSub⟩ :=
    bfsClosure_nodup_and_superset k deps
      ((deps root).filter (fun d => d != root && ![].contains d)) [root] hnd1
  exact ⟨hResNd, hSub root (by simp)⟩

theorem cyclic_dependency_graph_closure_exact :
    let deps := fun n =>
      if n == 1 then [2]
      else if n == 2 then [3]
      else if n == 3 then [2]
      else []
    takeGroupClosure [1, 2, 3] deps 1 = [1, 2, 3] := by
  decide

/-- General graph reachability and closure completeness when `allNodes` bounds the graph (`HoldingPromoter.takeGroup`). -/
inductive Reaches (deps : Nat → List Nat) : Nat → Nat → Prop where
  | refl (u : Nat) : Reaches deps u u
  | step {u v w : Nat} : v ∈ deps u → Reaches deps v w → Reaches deps u w

theorem Reaches.trans {deps : Nat → List Nat} {a b c : Nat}
    (hab : Reaches deps a b) (hbc : Reaches deps b c) : Reaches deps a c := by
  induction hab with
  | refl _ => exact hbc
  | step hEdge _ ih => exact Reaches.step hEdge (ih hbc)

private theorem nodup_sublist_length_le :
    ∀ {xs ys : List Nat}, xs.Nodup → (∀ x ∈ xs, x ∈ ys) → xs.length ≤ ys.length
  | [], _, _, _ => Nat.zero_le _
  | x :: xs, ys, hnd, hsub => by
    rw [List.nodup_cons] at hnd
    obtain ⟨hxNot, hndRest⟩ := hnd
    have hxIn : x ∈ ys := hsub x (by simp)
    have hEraseLen : (ys.erase x).length + 1 = ys.length := by
      have := List.length_erase_of_mem hxIn
      have hPos : 0 < ys.length := List.length_pos_of_mem hxIn
      omega
    have hSubRest : ∀ z ∈ xs, z ∈ ys.erase x := by
      intro z hz
      have hne : z ≠ x := fun h => hxNot (h ▸ hz)
      exact (List.mem_erase_of_ne hne).mpr (hsub z (List.mem_cons_of_mem x hz))
    have ih := nodup_sublist_length_le hndRest hSubRest
    simp only [List.length_cons]
    omega

private theorem contains_append_singleton_ne {xs : List Nat} {a u : Nat} (hne : u ≠ a) :
    (xs ++ [a]).contains u = xs.contains u := by
  cases h : xs.contains u with
  | true =>
    exact List.contains_iff_mem.mpr (List.mem_append_left [a] (List.contains_iff_mem.mp h))
  | false =>
    cases h2 : (xs ++ [a]).contains u with
    | false => rfl
    | true =>
      rcases List.mem_append.mp (List.contains_iff_mem.mp h2) with hInXs | hInSing
      · rw [List.contains_iff_mem.mpr hInXs] at h; cases h
      · simp only [List.mem_singleton] at hInSing; exact False.elim (hne hInSing)

private theorem sum_unvisited_edges_split (deps : Nat → List Nat) (cur : Nat) :
    ∀ (nodes : List Nat) (visited : List Nat),
      nodes.Nodup → cur ∈ nodes → visited.contains cur = false →
      (nodes.foldl (fun acc u => acc + if visited.contains u then 0 else (deps u).length) 0) =
        (deps cur).length +
          (nodes.foldl (fun acc u => acc + if (visited ++ [cur]).contains u then 0 else (deps u).length) 0) := by
  have fold_add : ∀ (xs : List Nat) (f : Nat → Nat) (init : Nat),
      xs.foldl (fun acc u => acc + f u) init = init + xs.foldl (fun acc u => acc + f u) 0 := by
    intro xs f
    induction xs with
    | nil => intro init; simp
    | cons a as ih =>
      intro init
      simp only [List.foldl_cons, Nat.zero_add]
      rw [ih (init + f a), ih (f a)]
      omega
  intro nodes visited hnd hmem hnot
  induction nodes with
  | nil => cases hmem
  | cons a as ih =>
    rw [List.nodup_cons] at hnd
    obtain ⟨haNotAs, hndAs⟩ := hnd
    simp only [List.foldl_cons, Nat.zero_add]
    rw [fold_add as _ (if visited.contains a then 0 else (deps a).length),
        fold_add as _ (if (visited ++ [cur]).contains a then 0 else (deps a).length)]
    rcases List.mem_cons.mp hmem with hEqCur | hmemAs
    · subst hEqCur
      have hAppCur : (visited ++ [cur]).contains cur = true := List.contains_iff_mem.mpr (by simp)
      have hRestEq : as.foldl (fun acc u => acc + if visited.contains u then 0 else (deps u).length) 0 =
          as.foldl (fun acc u => acc + if (visited ++ [cur]).contains u then 0 else (deps u).length) 0 := by
        have hfg : ∀ u ∈ as, (if visited.contains u then 0 else (deps u).length) =
            (if (visited ++ [cur]).contains u then 0 else (deps u).length) := by
          intro u hu
          have hne : u ≠ cur := fun h => haNotAs (h ▸ hu)
          rw [contains_append_singleton_ne hne]
        clear hnot hAppCur haNotAs hndAs ih hmem
        induction as with
        | nil => rfl
        | cons b bs ihb =>
          simp only [List.foldl_cons, Nat.zero_add]
          rw [fold_add bs _ (if visited.contains b then 0 else (deps b).length),
              fold_add bs _ (if (visited ++ [cur]).contains b then 0 else (deps b).length),
              hfg b (by simp),
              ihb (fun u hu => hfg u (List.mem_cons_of_mem b hu))]
      rw [hnot, hAppCur, hRestEq]
      simp
    · have hne : a ≠ cur := fun h => haNotAs (h ▸ hmemAs)
      rw [contains_append_singleton_ne hne, ih hndAs hmemAs]
      omega

private theorem bfsClosure_complete_aux
    (allNodes : List Nat) (deps : Nat → List Nat)
    (hNodesNd : allNodes.Nodup)
    (hGraphClosed : ∀ u ∈ allNodes, ∀ v ∈ deps u, v ∈ allNodes) :
    ∀ (fuel : Nat) (frontier visited : List Nat),
      visited.Nodup →
      (∀ v ∈ visited, v ∈ allNodes) →
      (∀ u ∈ frontier, u ∈ allNodes) →
      (∀ u ∈ visited, ∀ v ∈ deps u, v = u ∨ v ∈ visited ∨ v ∈ frontier) →
      frontier.length +
        allNodes.foldl (fun acc u => acc + if visited.contains u then 0 else (deps u).length) 0 ≤ fuel →
      let res := bfsClosure fuel deps frontier visited
      res.Nodup ∧
        (∀ x ∈ frontier, x ∈ res) ∧
        (∀ u ∈ res, ∀ v ∈ deps u, v ∈ res) := by
  intro fuel
  induction fuel with
  | zero =>
    intro frontier visited hVisNd _ _ hInv hFuel
    have hNil : frontier = [] := by
      cases frontier with
      | nil => rfl
      | cons _ _ => simp at hFuel
    subst hNil
    refine ⟨hVisNd, by simp, ?_⟩
    intro u hu v hv
    rcases hInv u hu v hv with rfl | hInVis | hInFront
    · exact hu
    · exact hInVis
    · simp at hInFront
  | succ fuel' ih =>
    intro frontier visited hVisNd hVisSub hFrontSub hInv hFuel
    cases frontier with
    | nil =>
      refine ⟨hVisNd, by simp, ?_⟩
      intro u hu v hv
      rcases hInv u hu v hv with rfl | hInVis | hInFront
      · exact hu
      · exact hInVis
      · simp at hInFront
    | cons cur rest =>
      dsimp only [bfsClosure]
      cases hc : visited.contains cur with
      | true =>
        simp only [↓reduceIte]
        have hCurVis : cur ∈ visited := List.contains_iff_mem.mp hc
        have hInv' : ∀ u ∈ visited, ∀ v ∈ deps u, v = u ∨ v ∈ visited ∨ v ∈ rest := by
          intro u hu v hv
          rcases hInv u hu v hv with rfl | hInV | hInF
          · exact Or.inl rfl
          · exact Or.inr (Or.inl hInV)
          · rcases List.mem_cons.mp hInF with rfl | hInRest
            · exact Or.inr (Or.inl hCurVis)
            · exact Or.inr (Or.inr hInRest)
        have hFrontSub' : ∀ u ∈ rest, u ∈ allNodes := fun u hu => hFrontSub u (List.mem_cons_of_mem cur hu)
        have hFuel' : rest.length +
            allNodes.foldl (fun acc u => acc + if visited.contains u then 0 else (deps u).length) 0 ≤ fuel' := by
          simp only [List.length_cons] at hFuel
          omega
        obtain ⟨hNdRes, hRestInRes, hClosedRes⟩ := ih rest visited hVisNd hVisSub hFrontSub' hInv' hFuel'
        obtain ⟨_, hVisSubRes⟩ := bfsClosure_nodup_and_superset fuel' deps rest visited hVisNd
        refine ⟨hNdRes, ?_, hClosedRes⟩
        intro w hw
        rcases List.mem_cons.mp hw with hEq | hwRest
        · subst hEq; exact hVisSubRes _ hCurVis
        · exact hRestInRes w hwRest
      | false =>
        simp only [Bool.false_eq_true, ↓reduceIte]
        let nextDeps := (deps cur).filter (fun d => d != cur && !visited.contains d)
        let visited' := visited ++ [cur]
        let frontier' := rest ++ nextDeps
        have hCurInAll : cur ∈ allNodes := hFrontSub cur (by simp)
        have hVisNd' : visited'.Nodup := nodup_append_singleton hVisNd hc
        have hVisSub' : ∀ v ∈ visited', v ∈ allNodes := by
          intro v hv
          rcases List.mem_append.mp hv with hvVis | hvCur
          · exact hVisSub v hvVis
          · simp only [List.mem_singleton] at hvCur; exact hvCur ▸ hCurInAll
        have hFrontSub' : ∀ u ∈ frontier', u ∈ allNodes := by
          intro u hu
          rcases List.mem_append.mp hu with huRest | huNext
          · exact hFrontSub u (List.mem_cons_of_mem cur huRest)
          · simp only [nextDeps, List.mem_filter] at huNext
            exact hGraphClosed cur hCurInAll u huNext.1
        have hInv' : ∀ u ∈ visited', ∀ v ∈ deps u, v = u ∨ v ∈ visited' ∨ v ∈ frontier' := by
          intro u hu v hv
          rcases List.mem_append.mp hu with huVis | huCur
          · rcases hInv u huVis v hv with rfl | hInVis | hInFront
            · exact Or.inl rfl
            · exact Or.inr (Or.inl (List.mem_append_left [cur] hInVis))
            · rcases List.mem_cons.mp hInFront with rfl | hInRest
              · exact Or.inr (Or.inl (by simp [visited']))
              · exact Or.inr (Or.inr (List.mem_append_left nextDeps hInRest))
          · simp only [List.mem_singleton] at huCur
            subst huCur
            by_cases hveq : v = u
            · exact Or.inl hveq
            · by_cases hvVis : visited.contains v = true
              · exact Or.inr (Or.inl (List.mem_append_left [u] (List.contains_iff_mem.mp hvVis)))
              · right; right
                apply List.mem_append_right rest
                simp only [nextDeps, List.mem_filter, Bool.and_eq_true, bne_iff_ne]
                refine ⟨hv, hveq, ?_⟩
                cases hvBool : visited.contains v with
                | false => rfl
                | true => exact False.elim (hvVis hvBool)
        have hSplit := sum_unvisited_edges_split deps cur allNodes visited hNodesNd hCurInAll hc
        have hNextLen : nextDeps.length ≤ (deps cur).length := List.length_filter_le _ _
        have hFuel' : frontier'.length +
            allNodes.foldl (fun acc u => acc + if visited'.contains u then 0 else (deps u).length) 0 ≤ fuel' := by
          simp only [List.length_cons] at hFuel
          have hFLen : frontier'.length = rest.length + nextDeps.length := List.length_append
          rw [hSplit] at hFuel
          dsimp only [visited']
          omega
        obtain ⟨hNdRes, hFrontInRes, hClosedRes⟩ :=
          ih frontier' visited' hVisNd' hVisSub' hFrontSub' hInv' hFuel'
        obtain ⟨_, hVisSubRes⟩ := bfsClosure_nodup_and_superset fuel' deps frontier' visited' hVisNd'
        refine ⟨hNdRes, ?_, hClosedRes⟩
        intro w hw
        rcases List.mem_cons.mp hw with hEq | hwRest
        · subst hEq; exact hVisSubRes _ (by simp [visited'])
        · exact hFrontInRes w (List.mem_append_left nextDeps hwRest)

theorem takeGroupClosure_closed_under_deps
    (allNodes : List Nat) (deps : Nat → List Nat) (root : Nat)
    (hNodesNd : allNodes.Nodup)
    (hRootIn : root ∈ allNodes)
    (hGraphClosed : ∀ u ∈ allNodes, ∀ v ∈ deps u, v ∈ allNodes) :
    let closure := takeGroupClosure allNodes deps root
    closure.Nodup ∧
      root ∈ closure ∧
      (∀ u ∈ closure, ∀ v ∈ deps u, v ∈ closure) ∧
      (∀ x, Reaches deps root x → x ∈ closure) := by
  intro closure
  have hFoldBound :
      1 + allNodes.foldl (fun acc u => acc + if ([] : List Nat).contains u then 0 else (deps u).length) 0 ≤
        allNodes.foldl (fun acc u => acc + 1 + (deps u).length) 2 := by
    suffices ∀ (xs : List Nat) (a b : Nat), a + 1 ≤ b →
        xs.foldl (fun acc u => acc + if ([] : List Nat).contains u then 0 else (deps u).length) a + 1 ≤
          xs.foldl (fun acc u => acc + 1 + (deps u).length) b by
      have h0 := this allNodes 0 2 (by omega)
      omega
    intro xs
    induction xs with
    | nil => intro a b hab; simpa using hab
    | cons u rest ih =>
      intro a b hab
      simp only [List.foldl_cons, List.contains_nil, Bool.false_eq_true, ↓reduceIte]
      exact ih (a + (deps u).length) (b + 1 + (deps u).length) (by omega)
  obtain ⟨hNd, hFrontIn, hClosed⟩ :=
    bfsClosure_complete_aux allNodes deps hNodesNd hGraphClosed
      (allNodes.foldl (fun acc u => acc + 1 + (deps u).length) 2)
      [root] [] (by simp) (by simp)
      (fun u hu => by simp only [List.mem_singleton] at hu; exact hu ▸ hRootIn)
      (by simp)
      (by simpa using hFoldBound)
  have hRootMem : root ∈ closure := hFrontIn root (by simp)
  refine ⟨hNd, hRootMem, hClosed, ?_⟩
  intro x hReach
  have hImp : ∀ a b, Reaches deps a b → a ∈ closure → b ∈ closure := by
    intro a b hr
    induction hr with
    | refl _ => exact id
    | step hEdge _ ih => exact fun ha => ih (hClosed _ ha _ hEdge)
  exact hImp root x hReach hRootMem

/-- Per-tick SCC/reverse-reachability memoization soundness (`HoldingPromoter.markReachingRoot`):
    a member `m` of `root`'s closure shares the exact same reachable dependency set iff `m` reaches `root`,
    whereas a unidirectional dependency `b` (`root → b`, `¬Reaches deps b root`) retains its own smaller closure! -/
theorem same_closure_when_member_reaches_root
    (deps : Nat → List Nat) (root m : Nat)
    (hRootToM : Reaches deps root m)
    (hMToRoot : Reaches deps m root) :
    ∀ x, Reaches deps m x ↔ Reaches deps root x := by
  intro x
  exact ⟨Reaches.trans hRootToM, Reaches.trans hMToRoot⟩

theorem unidirectional_ready_dep_not_suppressed_by_unready_parent :
    let deps := fun n => if n == 1 then [2] else []
    Reaches deps 1 2 ∧ ¬Reaches deps 2 1 := by
  refine ⟨Reaches.step (by simp) (Reaches.refl 2), ?_⟩
  intro h
  have hClosed2 : ∀ a b, Reaches (fun n => if n == 1 then [2] else []) a b → a = 2 → b = 2 := by
    intro a b hr
    induction hr with
    | refl _ => exact id
    | step hEdge _ _ =>
      intro ha
      subst ha
      simp at hEdge
  have := hClosed2 2 1 h rfl
  omega

/-- Arbitrary-length group promotion rollback induction (`HoldingPromoter.promote`). -/
structure PromotionState where
  registered : Nat → Option Nat
  occupancy : Nat → Bool
  ticketPtr : Nat → Option Nat
  quarantined : Nat → Bool

structure SavedRegistration where
  ship : Nat
  plotIdx : Nat
  priorOccupied : Bool
  priorTicket : Option Nat

inductive MemberLoadOutcome where
  | ok (plotIdx : Nat) (ptr : Option Nat)
  | failed
  deriving DecidableEq

def rollbackLoaded (loaded : List SavedRegistration) (st : PromotionState) : PromotionState :=
  loaded.reverse.foldl (fun cur reg =>
    { cur with
      registered := fun s => if s == reg.ship then none else cur.registered s
      occupancy := fun idx => if idx == reg.plotIdx then reg.priorOccupied else cur.occupancy idx
      ticketPtr := fun s => if s == reg.ship then reg.priorTicket else cur.ticketPtr s }) st

def promoteLoop (members : List (Nat × MemberLoadOutcome)) (allShips : List Nat)
    (loaded : List SavedRegistration) (st : PromotionState) : Bool × PromotionState :=
  match members with
  | [] => (true, st)
  | (ship, outcome) :: rest =>
    match outcome with
    | .ok plotIdx ptr =>
      let reg : SavedRegistration := ⟨ship, plotIdx, st.occupancy plotIdx, st.ticketPtr ship⟩
      let st' : PromotionState :=
        { registered := fun s => if s == ship then some plotIdx else st.registered s
          occupancy := fun idx => if idx == plotIdx then true else st.occupancy idx
          ticketPtr := fun s => if s == ship then ptr else st.ticketPtr s
          quarantined := fun s => if s == ship then false else st.quarantined s }
      promoteLoop rest allShips (loaded ++ [reg]) st'
    | .failed =>
      let unwound := rollbackLoaded loaded st
      (false, { unwound with quarantined := fun s => allShips.contains s || unwound.quarantined s })

private theorem rollback_preserves_state_gen
    (okMembers : List (Nat × Nat × Option Nat)) :
    ∀ (allShips : List Nat) (loaded : List SavedRegistration) (init cur : PromotionState),
      (okMembers.map Prod.fst).Nodup →
      (okMembers.map (fun m => m.2.1)).Nodup →
      (∀ m ∈ okMembers, init.registered m.1 = none) →
      (∀ r ∈ loaded, ∀ m ∈ okMembers, r.ship ≠ m.1 ∧ r.plotIdx ≠ m.2.1) →
      (rollbackLoaded loaded cur).registered = init.registered →
      (rollbackLoaded loaded cur).occupancy = init.occupancy →
      (rollbackLoaded loaded cur).ticketPtr = init.ticketPtr →
      ∀ failShip,
        let tail := (okMembers.map fun (s, p, ptr) => (s, MemberLoadOutcome.ok p ptr)) ++
          [(failShip, MemberLoadOutcome.failed)]
        let (ok, final) := promoteLoop tail allShips loaded cur
        ok = false ∧
          final.registered = init.registered ∧
          final.occupancy = init.occupancy ∧
          final.ticketPtr = init.ticketPtr ∧
          (∀ s ∈ allShips, final.quarantined s = true) := by
  induction okMembers with
  | nil =>
    intro allShips loaded init cur _ _ _ _ hReg hOcc hTkt failShip
    dsimp only [List.map_nil, List.nil_append, promoteLoop]
    refine ⟨rfl, hReg, hOcc, hTkt, ?_⟩
    intro s hs
    exact Bool.or_eq_true_iff.mpr (Or.inl (List.contains_iff_mem.mpr hs))
  | cons hd tl ih =>
    rcases hd with ⟨ship, plotIdx, ptr⟩
    intro allShips loaded init cur hShipNd hPlotNd hUnreg hDisj hReg hOcc hTkt failShip
    rw [List.map_cons, List.nodup_cons] at hShipNd hPlotNd
    obtain ⟨hShipNotTl, hShipTlNd⟩ := hShipNd
    obtain ⟨hPlotNotTl, hPlotTlNd⟩ := hPlotNd
    simp only [List.map_cons, List.cons_append, promoteLoop]
    let reg : SavedRegistration := ⟨ship, plotIdx, cur.occupancy plotIdx, cur.ticketPtr ship⟩
    let cur' : PromotionState :=
      { registered := fun s => if s == ship then some plotIdx else cur.registered s
        occupancy := fun idx => if idx == plotIdx then true else cur.occupancy idx
        ticketPtr := fun s => if s == ship then ptr else cur.ticketPtr s
        quarantined := fun s => if s == ship then false else cur.quarantined s }
    have hUnregShip : init.registered ship = none := hUnreg (ship, plotIdx, ptr) (by simp)
    have hShipNotLoaded : ∀ r ∈ loaded, r.ship ≠ ship :=
      fun r hr => (hDisj r hr (ship, plotIdx, ptr) (by simp)).1
    have hPlotNotLoaded : ∀ r ∈ loaded, r.plotIdx ≠ plotIdx :=
      fun r hr => (hDisj r hr (ship, plotIdx, ptr) (by simp)).2
    have hFoldShipUnchanged : ∀ (rs : List SavedRegistration) (st : PromotionState),
        (∀ r ∈ rs, r.ship ≠ ship) →
        (rs.foldl (fun c r =>
          { c with
            registered := fun s => if s == r.ship then none else c.registered s
            occupancy := fun idx => if idx == r.plotIdx then r.priorOccupied else c.occupancy idx
            ticketPtr := fun s => if s == r.ship then r.priorTicket else c.ticketPtr s }) st).registered ship =
          st.registered ship ∧
        (rs.foldl (fun c r =>
          { c with
            registered := fun s => if s == r.ship then none else c.registered s
            occupancy := fun idx => if idx == r.plotIdx then r.priorOccupied else c.occupancy idx
            ticketPtr := fun s => if s == r.ship then r.priorTicket else c.ticketPtr s }) st).ticketPtr ship =
          st.ticketPtr ship := by
      intro rs
      induction rs with
      | nil => intro st _; exact ⟨rfl, rfl⟩
      | cons r rest ihr =>
        intro st hne
        have hrNe : (ship == r.ship) = false := beq_false_of_ne (Ne.symm (hne r (by simp)))
        obtain ⟨ih1, ih2⟩ := ihr _ (fun x hx => hne x (List.mem_cons_of_mem r hx))
        rw [List.foldl_cons, ih1, ih2]
        simp [hrNe]
    have hFoldPlotUnchanged : ∀ (rs : List SavedRegistration) (st : PromotionState),
        (∀ r ∈ rs, r.plotIdx ≠ plotIdx) →
        (rs.foldl (fun c r =>
          { c with
            registered := fun s => if s == r.ship then none else c.registered s
            occupancy := fun idx => if idx == r.plotIdx then r.priorOccupied else c.occupancy idx
            ticketPtr := fun s => if s == r.ship then r.priorTicket else c.ticketPtr s }) st).occupancy plotIdx =
          st.occupancy plotIdx := by
      intro rs
      induction rs with
      | nil => intro st _; rfl
      | cons r rest ihr =>
        intro st hne
        have hrNe : (plotIdx == r.plotIdx) = false := beq_false_of_ne (Ne.symm (hne r (by simp)))
        rw [List.foldl_cons, ihr _ (fun x hx => hne x (List.mem_cons_of_mem r hx))]
        simp [hrNe]
    have hRevShip : ∀ r ∈ loaded.reverse, r.ship ≠ ship := by
      intro r hr; exact hShipNotLoaded r (List.mem_reverse.mp hr)
    have hRevPlot : ∀ r ∈ loaded.reverse, r.plotIdx ≠ plotIdx := by
      intro r hr; exact hPlotNotLoaded r (List.mem_reverse.mp hr)
    have hCurTkt : cur.ticketPtr ship = init.ticketPtr ship := by
      have h1 := (hFoldShipUnchanged loaded.reverse cur hRevShip).2
      have h2 := congrFun hTkt ship
      unfold rollbackLoaded at h2
      exact h1.symm.trans h2
    have hCurOcc : cur.occupancy plotIdx = init.occupancy plotIdx := by
      have h1 := hFoldPlotUnchanged loaded.reverse cur hRevPlot
      have h2 := congrFun hOcc plotIdx
      unfold rollbackLoaded at h2
      exact h1.symm.trans h2
    have hStepEq :
        (let step1 : PromotionState :=
          { cur' with
            registered := fun s => if s == reg.ship then none else cur'.registered s
            occupancy := fun idx => if idx == reg.plotIdx then reg.priorOccupied else cur'.occupancy idx
            ticketPtr := fun s => if s == reg.ship then reg.priorTicket else cur'.ticketPtr s }
         step1.registered = (fun s => if s == ship then none else cur.registered s) ∧
         step1.occupancy = cur.occupancy ∧
         step1.ticketPtr = cur.ticketPtr) := by
      refine ⟨?_, ?_, ?_⟩
      · funext s; by_cases hs : s = ship <;> simp [cur', reg, hs]
      · funext idx; by_cases hi : idx = plotIdx <;> simp [cur', reg, hi]
      · funext s; by_cases hs : s = ship <;> simp [cur', reg, hs]
    have hFoldCongr : ∀ (rs : List SavedRegistration) (a b : PromotionState),
        a.registered = b.registered → a.occupancy = b.occupancy → a.ticketPtr = b.ticketPtr →
        let f := fun (c : PromotionState) (r : SavedRegistration) =>
          { c with
            registered := fun s => if s == r.ship then none else c.registered s
            occupancy := fun idx => if idx == r.plotIdx then r.priorOccupied else c.occupancy idx
            ticketPtr := fun s => if s == r.ship then r.priorTicket else c.ticketPtr s }
        (rs.foldl f a).registered = (rs.foldl f b).registered ∧
          (rs.foldl f a).occupancy = (rs.foldl f b).occupancy ∧
          (rs.foldl f a).ticketPtr = (rs.foldl f b).ticketPtr := by
      intro rs
      induction rs with
      | nil => intro a b h1 h2 h3; exact ⟨h1, h2, h3⟩
      | cons r rest ihr =>
        intro a b h1 h2 h3
        dsimp only [List.foldl_cons]
        apply ihr
        · funext s; rw [h1]
        · funext idx; rw [h2]
        · funext s; rw [h3]
    have hCurRegShip : cur.registered ship = none := by
      have h1 := (hFoldShipUnchanged loaded.reverse cur hRevShip).1
      have h2 := congrFun hReg ship
      unfold rollbackLoaded at h2
      exact h1.symm.trans (h2.trans hUnregShip)
    have hRegEqCur : (fun s => if s == ship then none else cur.registered s) = cur.registered := by
      funext s
      by_cases hs : s = ship
      · subst hs; simp [hCurRegShip]
      · simp [beq_false_of_ne hs]
    have hRbNext :
        (rollbackLoaded (loaded ++ [reg]) cur').registered = init.registered ∧
        (rollbackLoaded (loaded ++ [reg]) cur').occupancy = init.occupancy ∧
        (rollbackLoaded (loaded ++ [reg]) cur').ticketPtr = init.ticketPtr := by
      unfold rollbackLoaded
      rw [List.reverse_append, List.reverse_singleton, List.singleton_append, List.foldl_cons]
      obtain ⟨hs1, hs2, hs3⟩ := hStepEq
      rw [hRegEqCur] at hs1
      obtain ⟨hf1, hf2, hf3⟩ := hFoldCongr loaded.reverse _ cur hs1 hs2 hs3
      exact ⟨hf1.trans hReg, hf2.trans hOcc, hf3.trans hTkt⟩
    have hDisj' : ∀ r ∈ loaded ++ [reg], ∀ m ∈ tl, r.ship ≠ m.1 ∧ r.plotIdx ≠ m.2.1 := by
      intro r hr m hm
      rcases List.mem_append.mp hr with hrOld | hrNew
      · exact hDisj r hrOld m (List.mem_cons_of_mem _ hm)
      · simp only [List.mem_singleton] at hrNew
        subst hrNew
        dsimp only [reg]
        dsimp only at hShipNotTl hPlotNotTl
        refine ⟨fun heq => hShipNotTl (by rw [heq]; exact List.mem_map_of_mem hm),
                fun heq => hPlotNotTl (by rw [heq]; exact List.mem_map_of_mem (f := fun m : Nat × Nat × Option Nat => m.2.1) hm)⟩
    exact ih allShips (loaded ++ [reg]) init cur' hShipTlNd hPlotTlNd
      (fun m hm => hUnreg m (List.mem_cons_of_mem _ hm))
      hDisj' hRbNext.1 hRbNext.2.1 hRbNext.2.2 failShip

theorem promote_prefix_then_fail_restores_exact_state
    (init : PromotionState) (okMembers : List (Nat × Nat × Option Nat))
    (failShip : Nat) (allShips : List Nat)
    (hShipNd : (okMembers.map Prod.fst).Nodup)
    (hPlotNd : (okMembers.map (fun m => m.2.1)).Nodup)
    (hUnreg : ∀ m ∈ okMembers, init.registered m.1 = none) :
    let group := (okMembers.map fun (s, p, ptr) => (s, MemberLoadOutcome.ok p ptr)) ++
      [(failShip, MemberLoadOutcome.failed)]
    let (ok, final) := promoteLoop group allShips [] init
    ok = false ∧
      final.registered = init.registered ∧
      final.occupancy = init.occupancy ∧
      final.ticketPtr = init.ticketPtr ∧
      (∀ s ∈ allShips, final.quarantined s = true) :=
  rollback_preserves_state_gen okMembers allShips [] init init
    hShipNd hPlotNd hUnreg (by simp) rfl rfl rfl failShip

/-- Condensed post-order closure summary memoization (`HoldingPromoter` Tarjan SCC summary cache):
    eliminates `O(N^2)` tail re-scans on unidirectional chains while preserving ready sub-chain promotion
    and per-root independent ticket-group budgets. -/
structure ClosureSummary where
  blocked : Bool
  ready : Bool
  minKey : Nat
  uncoveredCount : Nat
  deriving DecidableEq

def evalChainDirectAux (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat) :
    Nat → Nat → ClosureSummary
  | 0, k =>
    let blk := localBlocked k
    ⟨blk, !blk && localReady k, k, localUncov k⟩
  | fuel + 1, k =>
    if k < n then
      let child := evalChainDirectAux n localBlocked localReady localUncov fuel (k + 1)
      let blk := localBlocked k || child.blocked
      let rdy := !blk && localReady k && child.ready
      ⟨blk, rdy, min k child.minKey, localUncov k + child.uncoveredCount⟩
    else
      let blk := localBlocked k
      ⟨blk, !blk && localReady k, k, localUncov k⟩

def evalChainDirect (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (k : Nat) : ClosureSummary :=
  evalChainDirectAux n localBlocked localReady localUncov (n - k) k

def evalChainMemoAux (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat) :
    Nat → Nat → (Nat → Option ClosureSummary) → ClosureSummary × (Nat → Option ClosureSummary) × Nat
  | 0, k, cache =>
    match cache k with
    | some s => (s, cache, 0)
    | none =>
      let blk := localBlocked k
      let s : ClosureSummary := ⟨blk, !blk && localReady k, k, localUncov k⟩
      (s, (fun x => if x = k then some s else cache x), 1)
  | fuel + 1, k, cache =>
    match cache k with
    | some s => (s, cache, 0)
    | none =>
      if k < n then
        let (child, cache1, exp1) := evalChainMemoAux n localBlocked localReady localUncov fuel (k + 1) cache
        let blk := localBlocked k || child.blocked
        let rdy := !blk && localReady k && child.ready
        let s : ClosureSummary := ⟨blk, rdy, min k child.minKey, localUncov k + child.uncoveredCount⟩
        (s, (fun x => if x = k then some s else cache1 x), exp1 + 1)
      else
        let blk := localBlocked k
        let s : ClosureSummary := ⟨blk, !blk && localReady k, k, localUncov k⟩
        (s, (fun x => if x = k then some s else cache x), 1)

def evalChainMemoStep (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (k : Nat) (cache : Nat → Option ClosureSummary) :
    ClosureSummary × (Nat → Option ClosureSummary) × Nat :=
  evalChainMemoAux n localBlocked localReady localUncov (n - k) k cache

private theorem evalChainMemoAux_from_empty
    (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat) :
    ∀ (rem k : Nat),
      n - k = rem →
      k ≤ n →
      let (res, cache', exp) := evalChainMemoAux n localBlocked localReady localUncov rem k (fun _ => none)
      res = evalChainDirectAux n localBlocked localReady localUncov rem k ∧
        exp = rem + 1 ∧
        (∀ j, k ≤ j → j ≤ n → cache' j = some (evalChainDirect n localBlocked localReady localUncov j)) := by
  intro rem
  induction rem with
  | zero =>
    intro k hRem hLe
    have hkEq : k = n := by omega
    subst hkEq
    dsimp only [evalChainMemoAux, evalChainDirectAux]
    refine ⟨rfl, rfl, ?_⟩
    intro j hj1 hj2
    have hjEq : j = k := by omega
    subst hjEq
    simp [evalChainDirect, Nat.sub_self, evalChainDirectAux]
  | succ r ih =>
    intro k hRem hLe
    have hLt : k < n := by omega
    obtain ⟨hChildEq, hChildExp, hChildCache⟩ := ih (k + 1) (by omega) (by omega)
    dsimp only [evalChainMemoAux, evalChainDirectAux]
    simp only [hLt, ↓reduceIte]
    rw [hChildEq, hChildExp]
    refine ⟨rfl, rfl, ?_⟩
    intro j hj1 hj2
    by_cases hjk : j = k
    · subst hjk
      have hSubEq : n - j = r + 1 := by omega
      simp [evalChainDirect, hSubEq, evalChainDirectAux, hLt]
    · have hjGt : k + 1 ≤ j := by omega
      simpa [hjk] using hChildCache j hjGt hj2

def memoPassStep (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (state : List ClosureSummary × (Nat → Option ClosureSummary) × Nat) (r : Nat) :
    List ClosureSummary × (Nat → Option ClosureSummary) × Nat :=
  let (acc, cache, totalExp) := state
  let (s, cache', exp) := evalChainMemoStep n localBlocked localReady localUncov r cache
  (acc ++ [s], cache', totalExp + exp)

def runMemoChainPass (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (roots : List Nat) (initCache : Nat → Option ClosureSummary) :
    List ClosureSummary × (Nat → Option ClosureSummary) × Nat :=
  roots.foldl (memoPassStep n localBlocked localReady localUncov) ([], initCache, 0)

private theorem evalChainMemoStep_hit
    (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (r : Nat) (cache : Nat → Option ClosureSummary) (s : ClosureSummary)
    (hHit : cache r = some s) :
    evalChainMemoStep n localBlocked localReady localUncov r cache = (s, cache, 0) := by
  unfold evalChainMemoStep
  cases n - r <;> simp [evalChainMemoAux, hHit]

private theorem runMemoChainPass_all_cached
    (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (cache : Nat → Option ClosureSummary)
    (hCached : ∀ j, j ≤ n → cache j = some (evalChainDirect n localBlocked localReady localUncov j)) :
    ∀ (roots : List Nat) (acc : List ClosureSummary) (exp0 : Nat),
      (∀ r ∈ roots, r ≤ n) →
      roots.foldl (memoPassStep n localBlocked localReady localUncov) (acc, cache, exp0) =
        (acc ++ roots.map (evalChainDirect n localBlocked localReady localUncov), cache, exp0) := by
  intro roots
  induction roots with
  | nil => intro acc exp0 _; simp
  | cons r rs ih =>
    intro acc exp0 hSub
    have hrLe : r ≤ n := hSub r List.mem_cons_self
    have hHit := evalChainMemoStep_hit n localBlocked localReady localUncov r cache _ (hCached r hrLe)
    simp only [List.foldl_cons, memoPassStep, hHit, Nat.add_zero, List.map_cons]
    rw [ih (acc ++ [evalChainDirect n localBlocked localReady localUncov r]) exp0
      (fun x hx => hSub x (List.mem_cons_of_mem r hx))]
    simp [List.append_assoc]

theorem memoChainPass_linear_expansions_and_exact_summaries
    (n : Nat) (localBlocked localReady : Nat → Bool) (localUncov : Nat → Nat)
    (tailRoots : List Nat) (hTail : ∀ r ∈ tailRoots, r ≤ n) :
    let roots := 0 :: tailRoots
    let (summaries, _, totalExp) := runMemoChainPass n localBlocked localReady localUncov roots (fun _ => none)
    summaries = roots.map (evalChainDirect n localBlocked localReady localUncov) ∧
      totalExp = n + 1 := by
  intro roots
  unfold runMemoChainPass
  obtain ⟨hRes0, hExp0, hCache0⟩ :=
    evalChainMemoAux_from_empty n localBlocked localReady localUncov n 0 (by omega) (Nat.zero_le n)
  have hStep0 : memoPassStep n localBlocked localReady localUncov ([], (fun _ => none), 0) 0 =
      ([evalChainDirect n localBlocked localReady localUncov 0],
       (evalChainMemoStep n localBlocked localReady localUncov 0 (fun _ => none)).2.1,
       n + 1) := by
    unfold memoPassStep evalChainMemoStep
    simp only [Nat.sub_zero] at hRes0 hExp0 ⊢
    cases hEq : evalChainMemoAux n localBlocked localReady localUncov n 0 (fun _ => none) with
    | mk s rest =>
      cases rest with
      | mk c e =>
        simp only [hEq] at hRes0 hExp0 ⊢
        subst hRes0
        subst hExp0
        simp [evalChainDirect]
  dsimp only [roots, List.foldl_cons]
  rw [hStep0]
  rw [runMemoChainPass_all_cached n localBlocked localReady localUncov _
    (fun j hj => by simpa [evalChainMemoStep] using hCache0 j (Nat.zero_le j) hj)
    tailRoots [evalChainDirect n localBlocked localReady localUncov 0] (n + 1) hTail]
  exact ⟨rfl, rfl⟩

theorem chain_preserves_ready_subchain_and_independent_sub_budget :
    (let s0 := evalChainDirect 2 (fun _ => false) (fun k => k != 0) (fun k => if k == 0 then 1 else 0) 0
     let s1 := evalChainDirect 2 (fun _ => false) (fun k => k != 0) (fun k => if k == 0 then 1 else 0) 1
     s0.ready = false ∧ s1.ready = true) ∧
    (let p0 := evalChainDirect 1 (fun _ => false) (fun _ => false) (fun k => if k == 0 then 256 else 1) 0
     let c1 := evalChainDirect 1 (fun _ => false) (fun _ => false) (fun k => if k == 0 then 256 else 1) 1
     p0.uncoveredCount = 257 ∧ c1.uncoveredCount = 1 ∧ c1.minKey = 1) := by
  decide

end SableBetterTpsVerify.Promoter
