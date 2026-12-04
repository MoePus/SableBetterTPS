-- Java-Source: src/main/java/com/moepus/sablebettertps/tracking/SubLevelTrackingEngine.java sha256:a05ad5f741aeefbe13602ddd1c2a53a9375e6e997455e70931bc89193a599f96
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/tracking/ServerPlayerTrackingMixin.java sha256:3f23906645306acfeac5ca786cc084d699755ce4c0a241ab3a16ef0fac8c62e8
-- Java-Source: src/main/java/com/moepus/sablebettertps/mixin/tracking/SubLevelTrackingSystemMixin.java sha256:ec9a7c2cf04d3405b2fcd2553aceafaafec167e6e1a8debb4ce021b95e024b28
-- Java-Source: src/main/java/com/moepus/sablebettertps/tracking/PlayerUpdates.java sha256:ce86774f01bff5034927e61a1507a18fb6412c6d827fad56f1713ccc0b71c18f
-- Java-Source: src/main/java/com/moepus/sablebettertps/tracking/TrackingSyncEventHandler.java sha256:4969963e8a6db616a1a82ec9e17f9acfe6423fcf03e2f6d4f8263f602d567383
namespace SableBetterTpsVerify.TrackingSinglePass

structure Update where
  bounds : Option Nat
  move : Option Nat
  stop : Option Nat

structure Packets where
  bounds : List Nat
  moves : List Nat
  stops : List Nat
  deriving DecidableEq

def collect : List Update → Packets
  | [] => ⟨[], [], []⟩
  | u :: us =>
    let rest := collect us
    ⟨u.bounds.toList ++ rest.bounds, u.move.toList ++ rest.moves, u.stop.toList ++ rest.stops⟩

theorem same_streams (us : List Update) :
    (collect us).bounds = us.filterMap Update.bounds ∧
    (collect us).moves = us.filterMap Update.move ∧
    (collect us).stops = us.filterMap Update.stop := by
  induction us with
  | nil => simp [collect]
  | cons u us ih =>
    obtain ⟨hb, hm, hs⟩ := ih
    cases u with
    | mk b m s => cases b <;> cases m <;> cases s <;> simp [collect, List.filterMap, hb, hm, hs]

def pruneActive (active : Nat → Bool) (tracking : List Nat) : List Nat :=
  tracking.filter active

theorem pruneActive_exact_iff (active : Nat → Bool) (tracking : List Nat) (id : Nat) :
    id ∈ pruneActive active tracking ↔ id ∈ tracking ∧ active id = true :=
  List.mem_filter

structure Membership where
  world : Nat
  tracked : List Nat
  updating : Bool

def travel (s : Membership) (destination : Option Nat) : Membership :=
  match destination with
  | none => s
  | some w => if s.world = w then s else ⟨w, [], false⟩

def starts (s : Membership) (world : Nat) (visible : List Nat) : List Nat :=
  if world = s.world then visible.filter (fun ship => !s.tracked.contains ship) else []

theorem veto_preserves_plots (s : Membership) :
    travel s none = s ∧ starts (travel s none) s.world s.tracked = [] := by
  simp [travel, starts, List.filter_eq_nil_iff]

theorem confirmed_departure (s : Membership) (w : Nat) (different : s.world ≠ w) (ships : List Nat) :
    (travel s (some w)).tracked = [] ∧ (travel s (some w)).updating = false ∧
    starts (travel s (some w)) s.world ships = [] := by
  simp [travel, starts, different]

inductive Packet where
  | start (id : Nat)
  | bounds (id : Nat)
  deriving DecidableEq

def dispatch (s : Membership) (visible changed : List Nat) : List Packet :=
  (starts s s.world visible).map Packet.start ++ changed.map Packet.bounds

theorem every_start_precedes_every_bound (s : Membership) (visible changed : List Nat)
    (i j : Nat) (x y : Nat) (hs : (dispatch s visible changed)[i]? = some (.start x))
    (hb : (dispatch s visible changed)[j]? = some (.bounds y)) : i < j := by
  simp only [dispatch, List.getElem?_append, List.length_map, List.getElem?_map] at hs hb
  split at hs <;> split at hb
  · cases (starts s s.world visible)[j]? <;> simp_all
  · omega
  · cases changed[i - (starts s s.world visible).length]? <;> simp_all
  · cases changed[i - (starts s s.world visible).length]? <;> simp_all

-- Explicit pre-plugin motion classification, plugin callback mutation/removal, and post-filter idle info.
structure ShipSnapshot where
  id : Nat
  pose : Nat
  lastNetworkedPose : Nat
  lastNetworkedStopped : Bool
  removed : Bool
  deriving DecidableEq

inductive StagedKind where
  | move (frozenPose : Nat)
  | stop
  deriving DecidableEq

structure StagedUpdate where
  id : Nat
  kind : StagedKind
  deriving DecidableEq

def classifyPrePlugin (s : ShipSnapshot) : Option StagedUpdate :=
  if s.removed then none
  else if s.pose != s.lastNetworkedPose then
    some ⟨s.id, .move s.pose⟩
  else if !s.lastNetworkedStopped then
    some ⟨s.id, .stop⟩
  else
    none

def survivingUpdates (staged : List StagedUpdate) (aliveAfterPlugins : Nat → Bool) : List StagedUpdate :=
  staged.filter (fun u => aliveAfterPlugins u.id)

inductive IdlePacket where
  | none
  | info (stop : Bool)
  deriving DecidableEq

def resolvePlayerIdleInfo (wasUpdating pluginNeeded : Bool) (playerSurviving : List StagedUpdate) :
    IdlePacket × Bool :=
  let nowUpdating := wasUpdating || pluginNeeded || !playerSurviving.isEmpty
  if !nowUpdating then (.none, false)
  else if !playerSurviving.isEmpty then (.none, true)
  else if pluginNeeded then (.info false, true)
  else (.info true, false)

-- Pre-plugin classification immunity: if a ship was stationary (`pose = lastNetworkedPose`) with `lastNetworkedStopped = false`,
-- it is staged as `.stop` before plugins run; a plugin mutating its live pose cannot flip this tick's packet to `.move`.
theorem plugin_pose_mutation_preserves_stop_classification (id pose0 _mutatedPose : Nat) :
    let preShip : ShipSnapshot := ⟨id, pose0, pose0, false, false⟩
    let staged := (classifyPrePlugin preShip).toList
    -- Plugin mutates live pose to `mutatedPose` while leaving ship alive (`aliveAfterPlugins id = true`):
    survivingUpdates staged (fun _ => true) = [⟨id, .stop⟩] := by
  simp [classifyPrePlugin, survivingUpdates]

-- If a plugin removes the sole changed ship for an already-updating player (and `pluginNeeded = false`),
-- no move/stop is emitted for the removed ship AND the player receives `IdlePacket.info true` (clearing `currentlyUpdatingPlayers`).
theorem plugin_removing_sole_ship_emits_stop_idle_info (id pose0 pose1 : Nat) (hmov : pose1 ≠ pose0) :
    let preShip : ShipSnapshot := ⟨id, pose1, pose0, false, false⟩
    let staged := (classifyPrePlugin preShip).toList
    let surviving := survivingUpdates staged (fun x => x != id)
    surviving = [] ∧ resolvePlayerIdleInfo true false surviving = (.info true, false) := by
  have hne : (pose1 != pose0) = true := bne_iff_ne.mpr hmov
  simp [classifyPrePlugin, hne, survivingUpdates, resolvePlayerIdleInfo]

-- Re-entrant tick frame stack so a nested `tick` inside a plugin callback never clears the outer tick's player frame.
structure PlayerFrame where
  activePlayer : Option Nat
  moves : List Nat
  stops : List Nat
  deriving DecidableEq

def enterTickFrame (stack : List PlayerFrame) (p : Nat) : List PlayerFrame :=
  ⟨some p, [], []⟩ :: stack

def exitTickFrame (stack : List PlayerFrame) : List PlayerFrame :=
  stack.tail

theorem nested_tick_preserves_outer_player_frame (outer : PlayerFrame) (rest : List PlayerFrame) (innerPlayer : Nat) :
    let outerStack := outer :: rest
    let afterInner := exitTickFrame (enterTickFrame outerStack innerPlayer)
    afterInner.head? = some outer := by
  simp [enterTickFrame, exitTickFrame]

/-- Pre-incrementing `interpolationTick` before invoking `plugin.sendTrackingData(tickId)` assigns strictly
    monotonic, collision-free `tickId` values across re-entrant `tick` invocations and subsequent ticks. -/
def claimTickAndRunPlugin (curTick : Nat) : Nat → List Nat × Nat
  | 0 => ([curTick], curTick + 1)
  | d + 1 =>
    let (innerEmitted, afterInner) := claimTickAndRunPlugin (curTick + 1) d
    (curTick :: innerEmitted, afterInner)

theorem preIncrement_reentrant_plugin_emits_distinct_consecutive_ticks :
    let (emitted1, after1) := claimTickAndRunPlugin 0 1
    let (emitted2, after2) := claimTickAndRunPlugin after1 0
    emitted1 = [0, 1] ∧ after1 = 2 ∧ emitted2 = [2] ∧ after2 = 3 := by
  decide

theorem claimTickAndRunPlugin_advances_exact_count (d : Nat) :
    ∀ start : Nat,
      (claimTickAndRunPlugin start d).2 = start + d + 1 ∧
      (claimTickAndRunPlugin start d).1.length = d + 1 ∧
      (claimTickAndRunPlugin start d).1.head? = some start := by
  induction d with
  | zero =>
    intro start
    simp [claimTickAndRunPlugin]
  | succ d ih =>
    intro start
    unfold claimTickAndRunPlugin
    obtain ⟨hNext, hLen, _⟩ := ih (start + 1)
    dsimp only
    rw [hNext]
    refine ⟨by omega, ?_, rfl⟩
    simp [hLen]

/-- Lazy `Entry` materialization (`PlayerUpdates.StagedFrame`): freezing primitive pose/velocity before plugins and
    materializing packet `Entry` objects only when `recipients` is non-empty emits identical streams while performing
    zero `Entry` constructions when `recipients = []`. -/
def eagerMaterializeDispatch (u : StagedUpdate) (recipients : List Nat) : Nat × List (Nat × StagedKind) :=
  let allocs := match u.kind with | .move _ => 1 | .stop => 0
  (allocs, recipients.map (fun r => (r, u.kind)))

def lazyMaterializeDispatch (u : StagedUpdate) (recipients : List Nat) : Nat × List (Nat × StagedKind) :=
  match recipients with
  | [] => (0, [])
  | r :: rs =>
    let allocs := match u.kind with | .move _ => 1 | .stop => 0
    (allocs, (r :: rs).map (fun p => (p, u.kind)))

theorem lazyMaterialize_matches_eager_and_zero_alloc_without_recipients
    (u : StagedUpdate) (recipients : List Nat) :
    (lazyMaterializeDispatch u recipients).2 = (eagerMaterializeDispatch u recipients).2 ∧
    (recipients = [] → (lazyMaterializeDispatch u recipients).1 = 0) ∧
    (lazyMaterializeDispatch u recipients).1 ≤ 1 := by
  rcases u with ⟨id, kind⟩
  cases recipients <;> cases kind <;> simp [lazyMaterializeDispatch, eagerMaterializeDispatch]

/-- Client-side `ClientSubLevelInterpolation.receiveInfo` monotonic acceptance gate (`if tick < mostRecentTick then return`)
    and server-side reserved-slot FIFO outbound wire spooling across re-entrant plugin `tick` invocations. -/
def clientAcceptInfo (mostRecent : Option Nat) (tick : Nat) : Bool × Option Nat :=
  match mostRecent with
  | none => (true, some tick)
  | some prev => if decide (prev ≤ tick) then (true, some tick) else (false, some prev)

def clientAcceptedTicks : Option Nat → List Nat → List Nat
  | _, [] => []
  | mostRecent, t :: ts =>
    let (ok, nextMost) := clientAcceptInfo mostRecent t
    if ok then t :: clientAcceptedTicks nextMost ts
    else clientAcceptedTicks nextMost ts

def naiveImmediateWireTicks (curTick : Nat) : Nat → List Nat
  | 0 => [curTick]
  | d + 1 => naiveImmediateWireTicks (curTick + 1) d ++ [curTick]

def spooledWireTicks (curTick : Nat) : Nat → List Nat
  | 0 => [curTick]
  | d + 1 => curTick :: spooledWireTicks (curTick + 1) d

theorem naive_reentrant_wire_inverts_and_drops_outer_packet :
    naiveImmediateWireTicks 0 1 = [1, 0] ∧
      clientAcceptedTicks none (naiveImmediateWireTicks 0 1) = [1] := by
  decide

theorem spooledWireTicks_eq_claimed_ticks (d : Nat) :
    ∀ start : Nat, spooledWireTicks start d = (claimTickAndRunPlugin start d).1 := by
  induction d with
  | zero => intro start; rfl
  | succ d ih =>
    intro start
    simp [spooledWireTicks, claimTickAndRunPlugin, ih (start + 1)]

theorem spooledWireTicks_accepted_by_client (d : Nat) :
    ∀ (start : Nat) (mostRecent : Option Nat),
      (∀ prev, mostRecent = some prev → prev ≤ start) →
      clientAcceptedTicks mostRecent (spooledWireTicks start d) = spooledWireTicks start d := by
  induction d with
  | zero =>
    intro start mostRecent hBound
    cases mostRecent with
    | none => rfl
    | some prev =>
      have hle : prev ≤ start := hBound prev rfl
      simp [spooledWireTicks, clientAcceptedTicks, clientAcceptInfo, hle]
  | succ d ih =>
    intro start mostRecent hBound
    cases mostRecent with
    | none =>
      dsimp only [spooledWireTicks, clientAcceptedTicks, clientAcceptInfo]
      simp only [↓reduceIte]
      rw [ih (start + 1) (some start) (fun prev h => by injection h with heq; omega)]
    | some prev =>
      have hle : prev ≤ start := hBound prev rfl
      dsimp only [spooledWireTicks, clientAcceptedTicks, clientAcceptInfo]
      simp only [hle, decide_true, ↓reduceIte]
      rw [ih (start + 1) (some start) (fun p h => by injection h with heq; omega)]

/-- Reserved-slot outbound spooling preserves post-plugin removal filtering (`survivingUpdates`) for each frame `k`
    while emitting frames in strictly ascending `tickId` order so the client accepts every frame. -/
structure SpooledFramePacket where
  tickId : Nat
  updates : List StagedUpdate
  deriving DecidableEq

def buildSpooledFrames (start : Nat) : List (List StagedUpdate × (Nat → Bool)) → List SpooledFramePacket
  | [] => []
  | (staged, aliveAfterPlugin) :: innerFrames =>
    ⟨start, survivingUpdates staged aliveAfterPlugin⟩ :: buildSpooledFrames (start + 1) innerFrames

theorem buildSpooledFrames_preserves_filtering_and_wire_acceptance
    (start : Nat) (frames : List (List StagedUpdate × (Nat → Bool))) :
    (∀ i (hi : i < frames.length),
      ((buildSpooledFrames start frames).map SpooledFramePacket.updates)[i]? =
        some (survivingUpdates frames[i].1 frames[i].2)) ∧
      clientAcceptedTicks none ((buildSpooledFrames start frames).map SpooledFramePacket.tickId) =
        (buildSpooledFrames start frames).map SpooledFramePacket.tickId := by
  have hMapUpdates : ∀ (fs : List (List StagedUpdate × (Nat → Bool))) (cur : Nat),
      (buildSpooledFrames cur fs).map SpooledFramePacket.updates =
        fs.map (fun f => survivingUpdates f.1 f.2) := by
    intro fs
    induction fs with
    | nil => intro _; rfl
    | cons f rest ih => intro cur; simp [buildSpooledFrames, ih (cur + 1)]
  have hMapTicks : ∀ (fs : List (List StagedUpdate × (Nat → Bool))) (cur : Nat) (mr : Option Nat),
      (∀ prev, mr = some prev → prev ≤ cur) →
      clientAcceptedTicks mr ((buildSpooledFrames cur fs).map SpooledFramePacket.tickId) =
        (buildSpooledFrames cur fs).map SpooledFramePacket.tickId := by
    intro fs
    induction fs with
    | nil => intro _ _ _; rfl
    | cons hd tl ih =>
      rcases hd with ⟨staged, alive⟩
      intro cur mr hBound
      cases mr with
      | none =>
        simp only [buildSpooledFrames, List.map_cons, clientAcceptedTicks, clientAcceptInfo, ↓reduceIte]
        rw [ih (cur + 1) (some cur) (fun p h => by injection h with heq; omega)]
      | some prev =>
        have hle : prev ≤ cur := hBound prev rfl
        simp only [buildSpooledFrames, List.map_cons, clientAcceptedTicks, clientAcceptInfo, hle, decide_true, ↓reduceIte]
        rw [ih (cur + 1) (some cur) (fun p h => by injection h with heq; omega)]
  refine ⟨fun i hi => ?_, hMapTicks frames start none (fun _ h => nomatch h)⟩
  rw [hMapUpdates frames start, List.getElem?_map, List.getElem?_eq_getElem hi]
  rfl

/-- Server-client synchronization state for one `(player, plot)` pair.
    Models `SubLevelTrackingEngine.beginTick`/`finishTick` and `TrackingSyncEventHandler`. -/
structure PlotSyncState where
  serverTracking : Bool
  clientHasPlot : Bool
  clientCrashed : Bool
  deriving DecidableEq

def PlotSyncInv (s : PlotSyncState) : Prop :=
  s.serverTracking = s.clientHasPlot ∧ s.clientCrashed = false

inductive PlotSyncEvent where
  | tick (inLevelPlayers onlineInSameDim shouldLoad : Bool)
  | respawnSameDim
  | changeDimOrLogout
  | subLevelRemoved
  deriving DecidableEq

/-- Well-formedness of runtime inputs:
    a player present in `level.players()` is online in the same dimension,
    and a player who is no longer online in the same dimension has already
    discarded the client `ClientLevel` (so `clientHasPlot = false`). -/
def PlotSyncEvent.valid (s : PlotSyncState) : PlotSyncEvent → Prop
  | .tick inLevelPlayers onlineInSameDim _ =>
      (inLevelPlayers = true → onlineInSameDim = true) ∧
      (onlineInSameDim = false → s.clientHasPlot = false)
  | .respawnSameDim => True
  | .changeDimOrLogout => True
  | .subLevelRemoved => True

/-- Unprotected removal pass that silently drops any tracked UUID absent from `level.players()`. -/
def unguardedTick (inLevelPlayers shouldLoad : Bool) (s : PlotSyncState) : PlotSyncState :=
  let afterRemoval : PlotSyncState :=
    if s.serverTracking then
      if inLevelPlayers then
        if shouldLoad then s
        else { s with serverTracking := false, clientHasPlot := false }
      else
        { s with serverTracking := false }
    else s
  if inLevelPlayers && shouldLoad && !afterRemoval.serverTracking then
    if afterRemoval.clientHasPlot then
      { afterRemoval with serverTracking := true, clientCrashed := true }
    else
      { afterRemoval with serverTracking := true, clientHasPlot := true }
  else afterRemoval

/-- Counterexample: a 1-tick absence from `level.players()` while remaining in the same dimension
    silently drops `serverTracking` without sending `StopTracking`, so the next tick emits a
    duplicate `StartTracking` and crashes the client (`Plot already exists`). -/
theorem unguardedSilentDrop_crashes_client :
    let s0 : PlotSyncState := ⟨true, true, false⟩
    let s1 := unguardedTick false true s0
    let s2 := unguardedTick true true s1
    s1.serverTracking = false ∧ s1.clientHasPlot = true ∧ s2.clientCrashed = true := by
  decide

/-- Guarded transition matching `SubLevelTrackingEngine.beginTick`/`finishTick` and
    `TrackingSyncEventHandler`: when a tracked UUID is absent from `level.players()`,
    check `PlayerList` and only drop silently if the player is offline or in another dimension;
    if still online in the same dimension, preserve `serverTracking` (sending `StopTracking`
    if `!shouldLoad`). -/
def stepPlotSync (s : PlotSyncState) : PlotSyncEvent → PlotSyncState
  | .tick inLevelPlayers onlineInSameDim shouldLoad =>
      let afterRemoval : PlotSyncState :=
        if s.serverTracking then
          if inLevelPlayers then
            if shouldLoad then s
            else { s with serverTracking := false, clientHasPlot := false }
          else if onlineInSameDim then
            if shouldLoad then s
            else { s with serverTracking := false, clientHasPlot := false }
          else
            { s with serverTracking := false }
        else s
      if inLevelPlayers && shouldLoad && !afterRemoval.serverTracking then
        if afterRemoval.clientHasPlot then
          { afterRemoval with serverTracking := true, clientCrashed := true }
        else
          { afterRemoval with serverTracking := true, clientHasPlot := true }
      else afterRemoval
  | .respawnSameDim => s
  | .changeDimOrLogout => { s with serverTracking := false, clientHasPlot := false }
  | .subLevelRemoved =>
      if s.serverTracking then
        { s with serverTracking := false, clientHasPlot := false }
      else s

theorem stepPlotSync_preserves_inv (s : PlotSyncState) (e : PlotSyncEvent)
    (hInv : PlotSyncInv s) (hValid : e.valid s) :
    PlotSyncInv (stepPlotSync s e) := by
  rcases s with ⟨st, ch, cr⟩
  rcases hInv with ⟨hEq, hCr⟩
  dsimp only at hEq hCr
  subst hEq
  subst hCr
  cases e with
  | tick inLvl online load =>
    rcases hValid with ⟨hInImpl, hOffImpl⟩
    cases st <;> cases inLvl <;> cases online <;> cases load <;> simp_all [PlotSyncInv, stepPlotSync]
  | respawnSameDim =>
    exact ⟨rfl, rfl⟩
  | changeDimOrLogout =>
    exact ⟨rfl, rfl⟩
  | subLevelRemoved =>
    cases st <;> simp [PlotSyncInv, stepPlotSync]

def runPlotSync (s : PlotSyncState) : List PlotSyncEvent → PlotSyncState
  | [] => s
  | e :: es => runPlotSync (stepPlotSync s e) es

def validPlotTrace (s : PlotSyncState) : List PlotSyncEvent → Prop
  | [] => True
  | e :: es => e.valid s ∧ validPlotTrace (stepPlotSync s e) es

/-- Any valid trace starting from an empty plot never emits a duplicate `StartTracking`
    and maintains `serverTracking = clientHasPlot` at every step. -/
theorem runPlotSync_no_duplicate_start (events : List PlotSyncEvent)
    (hTrace : validPlotTrace ⟨false, false, false⟩ events) :
    PlotSyncInv (runPlotSync ⟨false, false, false⟩ events) := by
  suffices h : ∀ s es, PlotSyncInv s → validPlotTrace s es → PlotSyncInv (runPlotSync s es) from
    h ⟨false, false, false⟩ events ⟨rfl, rfl⟩ hTrace
  intro s es
  induction es generalizing s with
  | nil =>
    intro hInv _
    exact hInv
  | cons e rest ih =>
    intro hInv hValid
    rcases hValid with ⟨hHead, hTail⟩
    exact ih (stepPlotSync s e) (stepPlotSync_preserves_inv s e hInv hHead) hTail

end SableBetterTpsVerify.TrackingSinglePass
