-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/ConcurrentChunkStatusQueue.java sha256:8f2b22eeac957ca6f114221581b4470c596bb90750914e803081c7b450fb9426
-- Java-Source: src/main/java/com/moepus/sablebettertps/storage/SubLevelFootprintTicketTracker.java sha256:c6954a9a9479f69dff7d1940b29e3007205801a42ba9ed481001b9c662d60a2b
-- Java-Source: src/main/java/com/moepus/sablebettertps/tracking/PlayerTrackingPurger.java sha256:60852836f94d36bd02bd41d7f5a4bd9db38fd60ab785eb8898c80342df6b1ed5
namespace SableBetterTpsVerify.ChunkStatus

abbrev Queue := Nat → Option Bool
abbrev Update := Nat × Bool

def empty : Queue := fun _ => none

def post (q : Queue) (u : Update) : Queue :=
  fun c => if c = u.1 then some u.2 else q c

def restoreIfAbsent (q : Queue) (key : Nat) (fallback : Bool) : Queue :=
  fun c => if c = key then (q c).or (some fallback) else q c

def takeIfCurrent (q : Queue) (key : Nat) (seen : Bool) : Option Bool × Queue :=
  if q key = some seen then
    (some seen, fun c => if c = key then none else q c)
  else (none, q)

theorem takeIfCurrent_hit (q : Queue) (key : Nat) (seen : Bool) (h : q key = some seen) :
    (takeIfCurrent q key seen).1 = some seen ∧ (takeIfCurrent q key seen).2 key = none := by
  simp [takeIfCurrent, h]

theorem conditional_remove_preserves_latest (q : Queue) (key : Nat) (seen : Bool) :
    let (emitted, pending) := takeIfCurrent q key seen
    (pending key).or emitted = q key := by
  by_cases h : q key = some seen <;> simp [takeIfCurrent, h]

theorem conditional_remove_preserves_concurrent_override (q : Queue) (key : Nat) (seen newer : Bool)
    (hdiff : newer ≠ seen) :
    let q' := post q (key, newer)
    takeIfCurrent q' key seen = (none, q') := by
  have hne : some newer ≠ some seen := fun h => hdiff (Option.some.inj h)
  simp [takeIfCurrent, post, hne]

theorem conditional_remove_preserves_other_keys (q : Queue) (key other : Nat)
    (seen : Bool) (different : other ≠ key) :
    (takeIfCurrent q key seen).2 other = q other := by
  by_cases h : q key = some seen <;> simp [takeIfCurrent, h, different]

def drainKeys : List Nat → Queue → List Update × Queue
  | [], q => ([], q)
  | k :: ks, q =>
    match q k with
    | none => drainKeys ks q
    | some b =>
      let (emitted, q1) := takeIfCurrent q k b
      let (rest, q2) := drainKeys ks q1
      match emitted with
      | some v => ((k, v) :: rest, q2)
      | none => (rest, q2)

private theorem drainKeys_preserves_unlisted (k : Nat) :
    ∀ (ys : List Nat) (qy : Queue), k ∉ ys → qy k = none → (drainKeys ys qy).2 k = none
  | [], _, _, hk0 => hk0
  | y :: ys, qy, hnot, hk0 => by
    simp only [List.mem_cons, not_or] at hnot
    obtain ⟨hkNeY, hkNotYs⟩ := hnot
    unfold drainKeys
    cases hqy : qy y with
    | none => exact drainKeys_preserves_unlisted k ys qy hkNotYs hk0
    | some b =>
      simp only [takeIfCurrent, hqy, ↓reduceIte]
      exact drainKeys_preserves_unlisted k ys _ hkNotYs (by simpa [hkNeY] using hk0)

theorem drainKeys_clears_listed (keys : List Nat) (q : Queue) :
    ∀ k ∈ keys, (drainKeys keys q).2 k = none := by
  induction keys generalizing q with
  | nil => intro k hk; cases hk
  | cons x xs ih =>
    intro k hk
    unfold drainKeys
    rcases List.mem_cons.mp hk with rfl | hkxs
    · cases hqx : q k with
      | none =>
        by_cases hkin : k ∈ xs
        · exact ih q k hkin
        · exact drainKeys_preserves_unlisted k xs q hkin hqx
      | some b =>
        simp only [takeIfCurrent, hqx, ↓reduceIte]
        by_cases hkin : k ∈ xs
        · exact ih _ k hkin
        · exact drainKeys_preserves_unlisted k xs _ hkin (by simp)
    · cases hqx : q x with
      | none => exact ih q k hkxs
      | some b =>
        simp only [takeIfCurrent, hqx, ↓reduceIte]
        exact ih _ k hkxs

theorem drainKeys_quiescent_empties_and_emits (keys : List Nat) (q : Queue)
    (hcover : ∀ k, q k ≠ none → k ∈ keys) :
    (∀ k, (drainKeys keys q).2 k = none) ∧
    (∀ k b, keys.head? = some k → q k = some b → (k, b) ∈ (drainKeys keys q).1) := by
  refine ⟨fun k => ?_, ?_⟩
  · by_cases hq : q k = none
    · by_cases hmem : k ∈ keys
      · exact drainKeys_clears_listed keys q k hmem
      · exact drainKeys_preserves_unlisted k keys q hmem hq
    · exact drainKeys_clears_listed keys q k (hcover k hq)
  · intro k b hhead hqk
    cases keys with
    | nil => simp at hhead
    | cons x xs =>
      simp at hhead
      subst hhead
      simp [drainKeys, hqk, takeIfCurrent]

theorem restoreIfAbsent_preserves_newer_and_restores_missing (q : Queue) (key : Nat) (old newer : Bool) :
    restoreIfAbsent empty key old key = some old ∧
    restoreIfAbsent (post q (key, newer)) key old key = some newer := by
  simp [restoreIfAbsent, empty, post]

end SableBetterTpsVerify.ChunkStatus

namespace SableBetterTpsVerify.Tracking

structure Player where
  uuid : Nat
  level : Nat

def playerInLevel (p : Player) (targetLevel : Nat) : Option Player :=
  if p.level = targetLevel then some p else none

theorem local_player_filter_blocks_cross_dimension_removal (p : Player) (level : Nat) :
    playerInLevel p level = some p ↔ p.level = level := by
  by_cases h : p.level = level <;> simp [playerInLevel, h]

structure TrackingState where
  shipTracking : Nat → List Nat
  additionQueueTracking : List (List Nat)
  currentlyUpdatingPlayers : List Nat

def purgePlayer (s : TrackingState) (id : Nat) : TrackingState :=
  { shipTracking := fun ship => (s.shipTracking ship).filter (· != id)
    additionQueueTracking := s.additionQueueTracking.map (·.filter (· != id))
    currentlyUpdatingPlayers := s.currentlyUpdatingPlayers.filter (· != id) }

def shouldSendFullSyncForShip (s : TrackingState) (ship : Nat) (p : Player) (level : Nat) (inRange : Bool) : Bool :=
  p.level == level && inRange && !(s.shipTracking ship).contains p.uuid

theorem updating_other_ship_does_not_block_new_ship_sync
    (s : TrackingState) (shipA shipB : Nat) (p : Player) (level : Nat)
    (hlevel : p.level = level)
    (_hupdating : p.uuid ∈ s.currentlyUpdatingPlayers)
    (_htrackA : p.uuid ∈ s.shipTracking shipA)
    (hnotB : p.uuid ∉ s.shipTracking shipB) :
    shouldSendFullSyncForShip s shipB p level true = true := by
  simp [shouldSendFullSyncForShip, hlevel, hnotB]

theorem purge_enables_immediate_full_sync (s : TrackingState) (ship : Nat) (p : Player) (level : Nat)
    (localLevel : p.level = level) :
    let next := purgePlayer s p.uuid
    p.uuid ∉ next.shipTracking ship ∧
      (∀ ids ∈ next.additionQueueTracking, p.uuid ∉ ids) ∧
      p.uuid ∉ next.currentlyUpdatingPlayers ∧
      shouldSendFullSyncForShip next ship p level true = true := by
  simp [purgePlayer, shouldSendFullSyncForShip, localLevel]

def dedup : List Nat → List Nat
  | [] => []
  | x :: xs =>
    let rest := dedup xs
    if x ∈ rest then rest else x :: rest

theorem mem_dedup_iff (x : Nat) (xs : List Nat) : x ∈ dedup xs ↔ x ∈ xs := by
  induction xs with
  | nil => simp [dedup]
  | cons a as ih =>
    simp only [dedup]
    by_cases ha : a ∈ dedup as
    · simp only [ha, ↓reduceIte, ih, List.mem_cons]
      constructor
      · exact Or.inr
      · rintro (rfl | h)
        · exact ih.mp ha
        · exact h
    · simp only [ha, ↓reduceIte, List.mem_cons, ih]

def selectFootprintTargets (allChunks : List Nat) (externallyCovered : Nat → Bool) (cap : Nat) : List Nat :=
  if cap = 0 then []
  else
    let unique := dedup allChunks
    if unique.length ≤ cap then unique
    else
      let overhang := unique.filter (fun c => !externallyCovered c)
      if overhang.length ≤ cap then overhang else []

theorem footprint_targets_bounded (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat) :
    (selectFootprintTargets allChunks cov cap).length ≤ cap := by
  unfold selectFootprintTargets
  by_cases h0 : cap = 0
  · simp [h0]
  · simp only [h0, ↓reduceIte]
    by_cases hu : (dedup allChunks).length ≤ cap
    · simp [hu]
    · simp only [hu, ↓reduceIte]
      by_cases ho : (List.filter (fun c => !cov c) (dedup allChunks)).length ≤ cap
      · simp [ho]
      · simp [ho]

theorem small_footprint_promotes_all (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat)
    (hcap : 0 < cap) (hsmall : (dedup allChunks).length ≤ cap) :
    ∀ c ∈ allChunks, c ∈ selectFootprintTargets allChunks cov cap := by
  intro c hc
  have hcz : cap ≠ 0 := by omega
  simp only [selectFootprintTargets, hcz, ↓reduceIte, hsmall]
  exact (mem_dedup_iff c allChunks).mpr hc

theorem overhang_covers_uncovered (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat)
    (hcap : 0 < cap)
    (hover : ((dedup allChunks).filter (fun c => !cov c)).length ≤ cap) :
    ∀ c ∈ allChunks, cov c = true ∨ c ∈ selectFootprintTargets allChunks cov cap := by
  intro c hc
  have hcz : cap ≠ 0 := by omega
  have hcu : c ∈ dedup allChunks := (mem_dedup_iff c allChunks).mpr hc
  cases hcov : cov c with
  | true => exact Or.inl rfl
  | false =>
    right
    unfold selectFootprintTargets
    simp only [hcz, ↓reduceIte]
    by_cases hu : (dedup allChunks).length ≤ cap
    · simp [hu, hcu]
    · simp [hu, hover, List.mem_filter, hcu, hcov]

/-- Streaming uncovered-chunk early-exit scanner (`SubLevelFootprintTicketTracker.promoteOverhang`):
    accumulates at most `cap + 1` uncovered keys and drops `coveredSmall` as soon as unique count exceeds `cap`. -/
def streamOverhangLoop (cov : Nat → Bool) (cap : Nat) :
    List Nat → List Nat → Option (List Nat) → List Nat
  | [], uncov, some covSmall => uncov ++ covSmall
  | [], uncov, none => uncov
  | c :: cs, uncov, covSmall? =>
    let seenUncov := uncov.contains c
    let seenCov := match covSmall? with | some s => s.contains c | none => false
    if seenUncov || seenCov then
      streamOverhangLoop cov cap cs uncov covSmall?
    else if !cov c then
      let uncov' := uncov ++ [c]
      if cap < uncov'.length then []
      else
        let covSmall?' := match covSmall? with
          | some s => if cap < uncov'.length + s.length then none else some s
          | none => none
        streamOverhangLoop cov cap cs uncov' covSmall?'
    else
      let covSmall?' := match covSmall? with
        | some s =>
          let s' := s ++ [c]
          if cap < uncov.length + s'.length then none else some s'
        | none => none
      streamOverhangLoop cov cap cs uncov covSmall?'

def streamFootprintTargets (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat) : List Nat :=
  if cap = 0 then []
  else streamOverhangLoop cov cap allChunks [] (some [])

theorem dedup_nodup (xs : List Nat) : (dedup xs).Nodup := by
  induction xs with
  | nil => exact List.nodup_nil
  | cons a as ih =>
    dsimp only [dedup]
    by_cases ha : a ∈ dedup as
    · simp [ha, ih]
    · simp [ha, List.nodup_cons, ih]

private def removeVal (a : Nat) : List Nat → List Nat
  | [] => []
  | y :: ys => if y = a then removeVal a ys else y :: removeVal a ys

private theorem mem_removeVal_of_ne {a x : Nat} {ys : List Nat} (hne : x ≠ a) (hx : x ∈ ys) :
    x ∈ removeVal a ys := by
  induction ys with
  | nil => cases hx
  | cons y ys ih =>
    dsimp only [removeVal]
    rcases List.mem_cons.mp hx with rfl | hrest
    · simp [hne]
    · by_cases hya : y = a
      · simp [hya, ih hrest]
      · simp [hya, ih hrest]

private theorem length_removeVal_le (a : Nat) (ys : List Nat) :
    (removeVal a ys).length ≤ ys.length := by
  induction ys with
  | nil => simp [removeVal]
  | cons y ys ih =>
    dsimp only [removeVal]
    by_cases hya : y = a <;> simp [hya] <;> omega

private theorem length_removeVal_lt_of_mem {a : Nat} {ys : List Nat} (ha : a ∈ ys) :
    (removeVal a ys).length < ys.length := by
  induction ys with
  | nil => cases ha
  | cons y ys ih =>
    dsimp only [removeVal]
    rcases List.mem_cons.mp ha with rfl | hrest
    · simp only [↓reduceIte, List.length_cons]
      have hle := length_removeVal_le a ys
      omega
    · by_cases hya : y = a
      · simp only [hya, ↓reduceIte, List.length_cons]; have := ih hrest; omega
      · simp only [hya, ↓reduceIte, List.length_cons]; have := ih hrest; omega

private theorem nodup_length_le_of_subset {xs ys : List Nat}
    (hnd : xs.Nodup) (hsub : ∀ x ∈ xs, x ∈ ys) : xs.length ≤ ys.length := by
  induction xs generalizing ys with
  | nil => exact Nat.zero_le _
  | cons a as ih =>
    rw [List.nodup_cons] at hnd
    obtain ⟨haNotAs, hasNd⟩ := hnd
    have haYs : a ∈ ys := hsub a List.mem_cons_self
    have hlt := length_removeVal_lt_of_mem haYs
    have hle := ih (ys := removeVal a ys) hasNd (fun x hx =>
      mem_removeVal_of_ne (fun heq => haNotAs (heq ▸ hx)) (hsub x (List.mem_cons_of_mem a hx)))
    simp only [List.length_cons]
    omega

private theorem nodup_filter (p : Nat → Bool) {xs : List Nat} (hnd : xs.Nodup) :
    (xs.filter p).Nodup := by
  induction xs with
  | nil => exact List.nodup_nil
  | cons x xs ih =>
    rw [List.nodup_cons] at hnd
    dsimp only [List.filter]
    cases hp : p x with
    | false => exact ih hnd.2
    | true =>
      rw [List.nodup_cons]
      exact ⟨fun hm => hnd.1 (List.mem_filter.mp hm).1, ih hnd.2⟩

private theorem nodup_length_eq_of_equiv {xs ys : List Nat}
    (hndX : xs.Nodup) (hndY : ys.Nodup) (heq : ∀ x, x ∈ xs ↔ x ∈ ys) :
    xs.length = ys.length := by
  have h1 := nodup_length_le_of_subset hndX (fun x hx => (heq x).mp hx)
  have h2 := nodup_length_le_of_subset hndY (fun x hx => (heq x).mpr hx)
  omega

private theorem nodup_append_singleton {xs : List Nat} {c : Nat}
    (hnd : xs.Nodup) (hnot : c ∉ xs) : (xs ++ [c]).Nodup := by
  induction xs with
  | nil => simp
  | cons x xs ih =>
    rw [List.nodup_cons] at hnd
    simp only [List.mem_cons, not_or] at hnot
    rw [List.cons_append, List.nodup_cons]
    refine ⟨?_, ih hnd.2 hnot.2⟩
    intro hmem
    rcases List.mem_append.mp hmem with h1 | h2
    · exact hnd.1 h1
    · simp only [List.mem_singleton] at h2
      exact hnot.1 h2.symm

private theorem streamOverhangLoop_none_spec
    (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat) (hcz : cap ≠ 0)
    (hLarge : cap < (dedup allChunks).length) :
    ∀ (cs uncov : List Nat),
      uncov.Nodup →
      uncov.length ≤ cap →
      (∀ x ∈ uncov, x ∈ allChunks ∧ cov x = false) →
      (∀ x ∈ cs, x ∈ allChunks) →
      (∀ x ∈ allChunks, cov x = false → x ∈ uncov ∨ x ∈ cs) →
      let out := streamOverhangLoop cov cap cs uncov none
      out.Nodup ∧ out.length ≤ cap ∧
        (∀ x, x ∈ out ↔ x ∈ selectFootprintTargets allChunks cov cap) := by
  intro cs
  induction cs with
  | nil =>
    intro uncov hNd hLen hSub _ hComp
    dsimp only [streamOverhangLoop]
    have hNotSmall : ¬ (dedup allChunks).length ≤ cap := by omega
    let overhang := (dedup allChunks).filter (fun c => !cov c)
    have hEquiv : ∀ x, x ∈ uncov ↔ x ∈ overhang := by
      intro x
      simp only [overhang, List.mem_filter, mem_dedup_iff, Bool.not_eq_true']
      exact ⟨fun hx => hSub x hx, fun ⟨hAll, hc0⟩ => (hComp x hAll hc0).elim id (fun h => nomatch h)⟩
    have hOverNd : overhang.Nodup := nodup_filter _ (dedup_nodup allChunks)
    have hOverLen : overhang.length ≤ cap := by
      rw [← nodup_length_eq_of_equiv hNd hOverNd hEquiv]
      exact hLen
    refine ⟨hNd, hLen, fun x => ?_⟩
    unfold selectFootprintTargets
    simp only [hcz, ↓reduceIte, hNotSmall, overhang, hOverLen]
    exact hEquiv x
  | cons c rest ih =>
    intro uncov hNd hLen hSub hRemSub hComp
    dsimp only [streamOverhangLoop]
    cases hSeen : uncov.contains c with
    | true =>
      simp only [Bool.true_or, ↓reduceIte]
      have hcMem : c ∈ uncov := List.contains_iff_mem.mp hSeen
      exact ih uncov hNd hLen hSub (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
        (fun x hx hc0 => match hComp x hx hc0 with
          | Or.inl hu => Or.inl hu
          | Or.inr hcr => match List.mem_cons.mp hcr with
            | Or.inl hEq => Or.inl (hEq ▸ hcMem)
            | Or.inr hr => Or.inr hr)
    | false =>
      simp only [Bool.false_or]
      have hcNotMem : c ∉ uncov := fun hm => by rw [List.contains_iff_mem.mpr hm] at hSeen; cases hSeen
      cases hCov : cov c with
      | true =>
        simp only [Bool.not_true, Bool.false_eq_true, ↓reduceIte]
        exact ih uncov hNd hLen hSub (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
          (fun x hx hc0 => match hComp x hx hc0 with
            | Or.inl hu => Or.inl hu
            | Or.inr hcr => match List.mem_cons.mp hcr with
              | Or.inl hEq => by rw [hEq, hCov] at hc0; cases hc0
              | Or.inr hr => Or.inr hr)
      | false =>
        simp only [Bool.not_false, ↓reduceIte]
        let uncov' := uncov ++ [c]
        have hNd' : uncov'.Nodup := nodup_append_singleton hNd hcNotMem
        have hcAll : c ∈ allChunks := hRemSub c List.mem_cons_self
        have hSub' : ∀ x ∈ uncov', x ∈ allChunks ∧ cov x = false := by
          intro x hx
          rcases List.mem_append.mp hx with h1 | h2
          · exact hSub x h1
          · simp only [List.mem_singleton] at h2; exact h2 ▸ ⟨hcAll, hCov⟩
        by_cases hOverCap : cap < uncov'.length
        · simp only [uncov', hOverCap, ↓reduceIte]
          have hNotSmall : ¬ (dedup allChunks).length ≤ cap := by omega
          let overhang := (dedup allChunks).filter (fun z => !cov z)
          have hSubOver : ∀ x ∈ uncov', x ∈ overhang := by
            intro x hx
            obtain ⟨hA, hc0⟩ := hSub' x hx
            simp [overhang, List.mem_filter, mem_dedup_iff, hA, hc0]
          have hOverGt : ¬ overhang.length ≤ cap := by
            have := nodup_length_le_of_subset hNd' hSubOver
            omega
          refine ⟨List.nodup_nil, Nat.zero_le _, fun x => ?_⟩
          unfold selectFootprintTargets
          simp [hcz, hNotSmall, overhang, hOverGt]
        · simp only [uncov', hOverCap, ↓reduceIte]
          exact ih uncov' hNd' (by omega) hSub'
            (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
            (fun x hx hc0 => match hComp x hx hc0 with
              | Or.inl hu => Or.inl (List.mem_append_left [c] hu)
              | Or.inr hcr => match List.mem_cons.mp hcr with
                | Or.inl hEq => Or.inl (List.mem_append_right uncov (by simp [hEq]))
                | Or.inr hr => Or.inr hr)

private theorem nodup_disjoint_append {a b : List Nat}
    (hndA : a.Nodup) (hndB : b.Nodup) (hdisj : ∀ x ∈ a, x ∉ b) :
    (a ++ b).Nodup := by
  induction a with
  | nil => simpa using hndB
  | cons x xs ih =>
    rw [List.nodup_cons] at hndA
    rw [List.cons_append, List.nodup_cons]
    refine ⟨?_, ih hndA.2 (fun z hz => hdisj z (List.mem_cons_of_mem x hz))⟩
    intro hm
    rcases List.mem_append.mp hm with h1 | h2
    · exact hndA.1 h1
    · exact hdisj x List.mem_cons_self h2

private theorem streamOverhangLoop_some_spec
    (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat) (hcz : cap ≠ 0) :
    ∀ (cs uncov s : List Nat),
      uncov.Nodup →
      s.Nodup →
      (∀ x ∈ uncov, x ∈ allChunks ∧ cov x = false) →
      (∀ x ∈ s, x ∈ allChunks ∧ cov x = true) →
      (∀ x ∈ cs, x ∈ allChunks) →
      (∀ x ∈ allChunks, x ∈ uncov ∨ x ∈ s ∨ x ∈ cs) →
      uncov.length + s.length ≤ cap →
      let out := streamOverhangLoop cov cap cs uncov (some s)
      out.Nodup ∧ out.length ≤ cap ∧
        (∀ x, x ∈ out ↔ x ∈ selectFootprintTargets allChunks cov cap) := by
  intro cs
  induction cs with
  | nil =>
    intro uncov s hNdU hNdS hSubU hSubS _ hComp hSumLe
    dsimp only [streamOverhangLoop]
    have hDisj : ∀ x ∈ uncov, x ∉ s := fun x hxU hxS => by
      have h0 := (hSubU x hxU).2
      have h1 := (hSubS x hxS).2
      rw [h0] at h1; cases h1
    have hAppNd : (uncov ++ s).Nodup := nodup_disjoint_append hNdU hNdS hDisj
    have hAppLen : (uncov ++ s).length ≤ cap := by rw [List.length_append]; exact hSumLe
    have hEquiv : ∀ x, x ∈ uncov ++ s ↔ x ∈ dedup allChunks := by
      intro x
      rw [List.mem_append, mem_dedup_iff]
      constructor
      · rintro (hu | hs)
        · exact (hSubU x hu).1
        · exact (hSubS x hs).1
      · intro hAll
        rcases hComp x hAll with hu | hs | hnil
        · exact Or.inl hu
        · exact Or.inr hs
        · cases hnil
    have hSmall : (dedup allChunks).length ≤ cap := by
      rw [← nodup_length_eq_of_equiv hAppNd (dedup_nodup allChunks) hEquiv]
      exact hAppLen
    refine ⟨hAppNd, hAppLen, fun x => ?_⟩
    unfold selectFootprintTargets
    simp only [hcz, ↓reduceIte, hSmall]
    exact hEquiv x
  | cons c rest ih =>
    intro uncov s hNdU hNdS hSubU hSubS hRemSub hComp hSumLe
    dsimp only [streamOverhangLoop]
    by_cases hSeen : (uncov.contains c || s.contains c) = true
    · simp only [hSeen, ↓reduceIte]
      have hInUS : c ∈ uncov ∨ c ∈ s := by
        rw [Bool.or_eq_true, List.contains_iff_mem, List.contains_iff_mem] at hSeen
        exact hSeen
      exact ih uncov s hNdU hNdS hSubU hSubS
        (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
        (fun x hx => match hComp x hx with
          | Or.inl hu => Or.inl hu
          | Or.inr (Or.inl hs) => Or.inr (Or.inl hs)
          | Or.inr (Or.inr hcr) => match List.mem_cons.mp hcr with
            | Or.inl hEq => match hInUS with
              | Or.inl hu => Or.inl (hEq ▸ hu)
              | Or.inr hs => Or.inr (Or.inl (hEq ▸ hs))
            | Or.inr hr => Or.inr (Or.inr hr))
        hSumLe
    · simp only [Bool.not_eq_true] at hSeen
      simp only [hSeen, Bool.false_eq_true, ↓reduceIte]
      have hcNotU : c ∉ uncov := fun hm => by
        have : (uncov.contains c || s.contains c) = true := by simp; exact Or.inl hm
        rw [hSeen] at this; cases this
      have hcNotS : c ∉ s := fun hm => by
        have : (uncov.contains c || s.contains c) = true := by simp; exact Or.inr hm
        rw [hSeen] at this; cases this
      have hcAll : c ∈ allChunks := hRemSub c List.mem_cons_self
      cases hCov : cov c with
      | false =>
        simp only [Bool.not_false, ↓reduceIte]
        let uncov' := uncov ++ [c]
        have hNdU' : uncov'.Nodup := nodup_append_singleton hNdU hcNotU
        have hSubU' : ∀ x ∈ uncov', x ∈ allChunks ∧ cov x = false := by
          intro x hx
          rcases List.mem_append.mp hx with h1 | h2
          · exact hSubU x h1
          · simp only [List.mem_singleton] at h2; exact h2 ▸ ⟨hcAll, hCov⟩
        by_cases hOverU : cap < uncov'.length
        · simp only [uncov', hOverU, ↓reduceIte]
          have hSubDedup : ∀ x ∈ uncov', x ∈ dedup allChunks :=
            fun x hx => (mem_dedup_iff x allChunks).mpr (hSubU' x hx).1
          have hNotSmall : ¬ (dedup allChunks).length ≤ cap := by
            have := nodup_length_le_of_subset hNdU' hSubDedup; omega
          let overhang := (dedup allChunks).filter (fun z => !cov z)
          have hSubOver : ∀ x ∈ uncov', x ∈ overhang := by
            intro x hx
            obtain ⟨hA, hc0⟩ := hSubU' x hx
            simp [overhang, List.mem_filter, mem_dedup_iff, hA, hc0]
          have hOverGt : ¬ overhang.length ≤ cap := by
            have := nodup_length_le_of_subset hNdU' hSubOver; omega
          refine ⟨List.nodup_nil, Nat.zero_le _, fun x => ?_⟩
          unfold selectFootprintTargets
          simp [hcz, hNotSmall, overhang, hOverGt]
        · simp only [uncov', hOverU, ↓reduceIte]
          by_cases hDropS : cap < uncov'.length + s.length
          · simp only [uncov', hDropS, ↓reduceIte]
            have hDisj' : ∀ x ∈ uncov', x ∉ s := fun x hxU hxS => by
              have h0 := (hSubU' x hxU).2; have h1 := (hSubS x hxS).2; rw [h0] at h1; cases h1
            have hCombinedNd : (uncov' ++ s).Nodup := nodup_disjoint_append hNdU' hNdS hDisj'
            have hCombinedSub : ∀ x ∈ uncov' ++ s, x ∈ dedup allChunks := by
              intro x hx
              rw [mem_dedup_iff]
              rcases List.mem_append.mp hx with hu | hs
              · exact (hSubU' x hu).1
              · exact (hSubS x hs).1
            have hLarge : cap < (dedup allChunks).length := by
              have hle := nodup_length_le_of_subset hCombinedNd hCombinedSub
              rw [List.length_append] at hle
              omega
            exact streamOverhangLoop_none_spec allChunks cov cap hcz hLarge rest uncov' hNdU'
              (by omega) hSubU' (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
              (fun x hx hc0 => match hComp x hx with
                | Or.inl hu => Or.inl (List.mem_append_left [c] hu)
                | Or.inr (Or.inl hs) => by rw [(hSubS x hs).2] at hc0; cases hc0
                | Or.inr (Or.inr hcr) => match List.mem_cons.mp hcr with
                  | Or.inl hEq => Or.inl (List.mem_append_right uncov (by simp [hEq]))
                  | Or.inr hr => Or.inr hr)
          · simp only [uncov', hDropS, ↓reduceIte]
            exact ih uncov' s hNdU' hNdS hSubU' hSubS
              (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
              (fun x hx => match hComp x hx with
                | Or.inl hu => Or.inl (List.mem_append_left [c] hu)
                | Or.inr (Or.inl hs) => Or.inr (Or.inl hs)
                | Or.inr (Or.inr hcr) => match List.mem_cons.mp hcr with
                  | Or.inl hEq => Or.inl (List.mem_append_right uncov (by simp [hEq]))
                  | Or.inr hr => Or.inr (Or.inr hr))
              (by omega)
      | true =>
        simp only [Bool.not_true, Bool.false_eq_true, ↓reduceIte]
        let s' := s ++ [c]
        have hNdS' : s'.Nodup := nodup_append_singleton hNdS hcNotS
        have hSubS' : ∀ x ∈ s', x ∈ allChunks ∧ cov x = true := by
          intro x hx
          rcases List.mem_append.mp hx with h1 | h2
          · exact hSubS x h1
          · simp only [List.mem_singleton] at h2; exact h2 ▸ ⟨hcAll, hCov⟩
        by_cases hDropS : cap < uncov.length + s'.length
        · simp only [s', hDropS, ↓reduceIte]
          have hDisj' : ∀ x ∈ uncov, x ∉ s' := fun x hxU hxS => by
            have h0 := (hSubU x hxU).2; have h1 := (hSubS' x hxS).2; rw [h0] at h1; cases h1
          have hCombinedNd : (uncov ++ s').Nodup := nodup_disjoint_append hNdU hNdS' hDisj'
          have hCombinedSub : ∀ x ∈ uncov ++ s', x ∈ dedup allChunks := by
            intro x hx
            rw [mem_dedup_iff]
            rcases List.mem_append.mp hx with hu | hs
            · exact (hSubU x hu).1
            · exact (hSubS' x hs).1
          have hLarge : cap < (dedup allChunks).length := by
            have hle := nodup_length_le_of_subset hCombinedNd hCombinedSub
            rw [List.length_append] at hle
            omega
          exact streamOverhangLoop_none_spec allChunks cov cap hcz hLarge rest uncov hNdU
            (by omega) hSubU (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
            (fun x hx hc0 => match hComp x hx with
              | Or.inl hu => Or.inl hu
              | Or.inr (Or.inl hs) => by rw [(hSubS x hs).2] at hc0; cases hc0
              | Or.inr (Or.inr hcr) => match List.mem_cons.mp hcr with
                | Or.inl hEq => by rw [hEq, hCov] at hc0; cases hc0
                | Or.inr hr => Or.inr hr)
        · simp only [s', hDropS, ↓reduceIte]
          exact ih uncov s' hNdU hNdS' hSubU hSubS'
            (fun x hx => hRemSub x (List.mem_cons_of_mem c hx))
            (fun x hx => match hComp x hx with
              | Or.inl hu => Or.inl hu
              | Or.inr (Or.inl hs) => Or.inr (Or.inl (List.mem_append_left [c] hs))
              | Or.inr (Or.inr hcr) => match List.mem_cons.mp hcr with
                | Or.inl hEq => Or.inr (Or.inl (List.mem_append_right s (by simp [hEq])))
                | Or.inr hr => Or.inr (Or.inr hr))
            (by omega)

theorem streamFootprintTargets_matches_select (allChunks : List Nat) (cov : Nat → Bool) (cap : Nat) :
    (streamFootprintTargets allChunks cov cap).Nodup ∧
      (streamFootprintTargets allChunks cov cap).length ≤ cap ∧
      (∀ x, x ∈ streamFootprintTargets allChunks cov cap ↔ x ∈ selectFootprintTargets allChunks cov cap) := by
  unfold streamFootprintTargets
  by_cases hcz : cap = 0
  · simp [hcz, selectFootprintTargets]
  · simp only [hcz, ↓reduceIte]
    exact streamOverhangLoop_some_spec allChunks cov cap hcz allChunks [] []
      List.nodup_nil List.nodup_nil
      (fun _ h => nomatch h) (fun _ h => nomatch h)
      (fun _ h => h) (fun _ h => Or.inr (Or.inr h)) (Nat.zero_le _)

/-- Permutation invariance: reordering multi-member footprints preserves exact target set membership and `≤ cap` bound. -/
theorem selectFootprintTargets_perm_equiv
    (xs ys : List Nat) (cov : Nat → Bool) (cap : Nat)
    (hperm : ∀ c, c ∈ xs ↔ c ∈ ys) :
    ∀ x, x ∈ selectFootprintTargets xs cov cap ↔ x ∈ selectFootprintTargets ys cov cap := by
  have hDedupEq : (dedup xs).length = (dedup ys).length :=
    nodup_length_eq_of_equiv (dedup_nodup xs) (dedup_nodup ys) (fun c => by
      rw [mem_dedup_iff, mem_dedup_iff]; exact hperm c)
  have hOverEq : ((dedup xs).filter (fun c => !cov c)).length =
      ((dedup ys).filter (fun c => !cov c)).length :=
    nodup_length_eq_of_equiv
      (nodup_filter _ (dedup_nodup xs))
      (nodup_filter _ (dedup_nodup ys))
      (fun c => by simp only [List.mem_filter, mem_dedup_iff]; rw [hperm c])
  intro x
  unfold selectFootprintTargets
  by_cases hcz : cap = 0
  · simp [hcz]
  · simp only [hcz, ↓reduceIte]
    rw [hDedupEq]
    by_cases hSmall : (dedup ys).length ≤ cap
    · simp only [hSmall, ↓reduceIte, mem_dedup_iff]
      exact hperm x
    · simp only [hSmall, ↓reduceIte]
      rw [hOverEq]
      by_cases hOver : ((dedup ys).filter (fun c => !cov c)).length ≤ cap
      · simp only [hOver, ↓reduceIte, List.mem_filter, mem_dedup_iff]
        rw [hperm x]
      · simp [hOver]

theorem streamFootprintTargets_perm_invariant
    (xs ys : List Nat) (cov : Nat → Bool) (cap : Nat)
    (hperm : ∀ c, c ∈ xs ↔ c ∈ ys) :
    (streamFootprintTargets xs cov cap).length ≤ cap ∧
      (streamFootprintTargets ys cov cap).length ≤ cap ∧
      (∀ x, x ∈ streamFootprintTargets xs cov cap ↔ x ∈ streamFootprintTargets ys cov cap) := by
  obtain ⟨_, hLenX, hEqX⟩ := streamFootprintTargets_matches_select xs cov cap
  obtain ⟨_, hLenY, hEqY⟩ := streamFootprintTargets_matches_select ys cov cap
  refine ⟨hLenX, hLenY, fun x => ?_⟩
  rw [hEqX x, hEqY x]
  exact selectFootprintTargets_perm_equiv xs ys cov cap hperm x

/-- Concrete mixed-coverage `cap = 1` differential check across both member orders (`[covered, uncovered]` vs `[uncovered, covered]`). -/
theorem twoColumn_mixed_cap1_both_orders_select_uncovered_only :
    let cov := fun c : Nat => c == 0
    streamFootprintTargets [0, 1] cov 1 = [1] ∧
      streamFootprintTargets [1, 0] cov 1 = [1] := by
  decide

/-- Multi-member uncovered insertion and diagnostic bound: across arbitrary overlapping footprints, uncovered insertions
    never exceed `cap + 1`, and oversized diagnostic reporting performs zero post-exit cell visits. -/
def streamMultiUncoveredInsertions (cov : Nat → Bool) (cap : Nat) :
    List Nat → List Nat → Option (List Nat) → Nat
  | [], _, _ => 0
  | c :: cs, uncov, covSmall? =>
    let seenUncov := uncov.contains c
    let seenCov := match covSmall? with | some s => s.contains c | none => false
    if seenUncov || seenCov then
      streamMultiUncoveredInsertions cov cap cs uncov covSmall?
    else if !cov c then
      let uncov' := uncov ++ [c]
      if cap < uncov'.length then 1 -- diagnostic reports `(uncov'.length, memberCount)` in O(1) with 0 extra cell scans
      else
        let covSmall?' := match covSmall? with
          | some s => if cap < uncov'.length + s.length then none else some s
          | none => none
        1 + streamMultiUncoveredInsertions cov cap cs uncov' covSmall?'
    else
      let covSmall?' := match covSmall? with
        | some s =>
          let s' := s ++ [c]
          if cap < uncov.length + s'.length then none else some s'
        | none => none
      streamMultiUncoveredInsertions cov cap cs uncov covSmall?'

theorem streamMultiUncoveredInsertions_le_cap_succ
    (cov : Nat → Bool) (cap : Nat) :
    ∀ (cs uncov : List Nat) (covSmall? : Option (List Nat)),
      uncov.length ≤ cap →
      streamMultiUncoveredInsertions cov cap cs uncov covSmall? ≤ cap + 1 - uncov.length := by
  intro cs
  induction cs with
  | nil => intro _ _ _; simp [streamMultiUncoveredInsertions]
  | cons c rest ih =>
    intro uncov covSmall? hle
    dsimp only [streamMultiUncoveredInsertions]
    by_cases hSeen : (uncov.contains c || match covSmall? with | some s => s.contains c | none => false) = true
    · simp only [hSeen, ↓reduceIte]
      exact ih uncov covSmall? hle
    · simp only [Bool.not_eq_true] at hSeen
      simp only [hSeen, Bool.false_eq_true, ↓reduceIte]
      clear hSeen
      cases hCov : cov c with
      | false =>
        simp only [Bool.not_false, ↓reduceIte]
        by_cases hOver : cap < (uncov ++ [c]).length
        · simp only [hOver, ↓reduceIte]; omega
        · simp only [hOver, ↓reduceIte]
          have hLen' : (uncov ++ [c]).length = uncov.length + 1 := by simp
          have hRec := ih (uncov ++ [c])
            (match covSmall? with
              | some s => if cap < (uncov ++ [c]).length + s.length then none else some s
              | none => none)
            (by omega)
          omega
      | true =>
        simp only [Bool.not_true, Bool.false_eq_true, ↓reduceIte]
        exact ih uncov
          (match covSmall? with
            | some s => if cap < uncov.length + (s ++ [c]).length then none else some (s ++ [c])
            | none => none)
          hle

def streamSingleRectQueries (cov : Nat → Bool) (cap : Nat) : List Nat → Nat → Nat
  | [], _ => 0
  | c :: cs, foundUncov =>
    if !cov c then
      let found' := foundUncov + 1
      if cap < found' then 1 else 1 + streamSingleRectQueries cov cap cs found'
    else
      1 + streamSingleRectQueries cov cap cs foundUncov

theorem streamSingleRectQueries_all_uncovered_le_cap_succ
    (cov : Nat → Bool) (cap : Nat) :
    ∀ (cs : List Nat) (found : Nat),
      found ≤ cap →
      (∀ c ∈ cs, cov c = false) →
      streamSingleRectQueries cov cap cs found ≤ cap + 1 - found := by
  intro cs
  induction cs with
  | nil => intro _ _; simp [streamSingleRectQueries]
  | cons c rest ih =>
    intro found hle hall
    have hc0 : cov c = false := hall c List.mem_cons_self
    dsimp only [streamSingleRectQueries]
    simp only [hc0, Bool.not_false, ↓reduceIte]
    by_cases hover : cap < found + 1
    · simp only [hover, ↓reduceIte]; omega
    · simp only [hover, ↓reduceIte]
      have hrec := ih (found + 1) (by omega) (fun x hx => hall x (List.mem_cons_of_mem c hx))
      omega

def int64Min : BitVec 64 := 0x8000000000000000#64

def isFootprintExpired64 (last now : BitVec 64) : Bool :=
  BitVec.sle (int64Min + 21#64) now && BitVec.slt last (now - 20#64)

theorem isFootprintExpired64_iff_gt_20 (last now : BitVec 64) :
    isFootprintExpired64 last now = true ↔ now.toInt - last.toInt > 20 := by
  unfold isFootprintExpired64 int64Min
  have hl := last.isLt
  have hn := now.isLt
  simp only [Bool.and_eq_true, BitVec.sle_eq_decide, BitVec.slt_eq_decide, decide_eq_true_eq,
    BitVec.toInt_eq_toNat_cond, BitVec.toNat_sub, BitVec.toNat_add, BitVec.toNat_ofNat]
  omega

def shouldEvictFootprintTicket (closing : Bool) (deleted : Option Nat)
    (owner : Nat) (last now : BitVec 64) : Bool :=
  closing || deleted == some owner || isFootprintExpired64 last now

theorem closing_or_deleted_evicts_immediately (deleted : Option Nat) (owner : Nat) (t : BitVec 64) :
    shouldEvictFootprintTicket true deleted owner t t = true ∧
    shouldEvictFootprintTicket false (some owner) owner t t = true := by
  simp [shouldEvictFootprintTicket]

theorem refresh_cadence_retains_active_ticket (last now : BitVec 64)
    (hcadence : now.toInt - last.toInt < 5) :
    shouldEvictFootprintTicket false none 0 last now = false := by
  unfold shouldEvictFootprintTicket
  simp only [Bool.false_or]
  cases hexp : isFootprintExpired64 last now with
  | false => rfl
  | true =>
    have hgt := (isFootprintExpired64_iff_gt_20 last now).mp hexp
    omega

inductive TicketNamespace where
  | footprint
  | subLevelForced
  deriving DecidableEq

structure ScopedTicket where
  ns : TicketNamespace
  owner : UInt64 × UInt64
  chunk : Nat
  deriving DecidableEq

def removeFootprintOwner (owner : UInt64 × UInt64) (tickets : List ScopedTicket) : List ScopedTicket :=
  tickets.filter fun t => !(t.ns == .footprint && t.owner == owner)

theorem footprint_ticket_namespace_isolates_all_uuids
    (ownerA ownerB : UInt64 × UInt64) (chunk : Nat) (tickets : List ScopedTicket)
    (hpresent : ⟨.subLevelForced, ownerB, chunk⟩ ∈ tickets) :
    ⟨.subLevelForced, ownerB, chunk⟩ ∈ removeFootprintOwner ownerA tickets := by
  simp [removeFootprintOwner, List.mem_filter, hpresent]

end SableBetterTpsVerify.Tracking
