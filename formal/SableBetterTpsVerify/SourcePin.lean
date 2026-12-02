-- Java-Source: src/main/java/com/moepus/sablebettertps/MixinFeature.java sha256:d0772599587930e2b92b4bc55a52e32b15da24c4596f208b9d425e7d9131dcaa
-- Java-Source: src/main/java/com/moepus/sablebettertps/MixinPlugin.java sha256:f096200c229aae6ce9cf6ca81795f706e4cf636d96280507ca3af1093efe73de
-- Java-Source: src/test/java/com/moepus/sablebettertps/formal/FormalSourcePinTest.java sha256:858dd611e12369d3d2a990b39c7623d442f235c790852b459bb589367e24ab5b
-- Java-Source: src/test/java/com/moepus/sablebettertps/formal/SourcePins.java sha256:c7bb06ba6cb8712bf8c5a9fd13a125ee87042195a846fc45ff9fce335a51593e
namespace SableBetterTpsVerify.SourcePin

structure Pin where
  source : String
  target : String
  digest : String
  deriving DecidableEq

def reciprocal (pins : List Pin) (digest : String → String) (p : Pin) : Bool :=
  p.digest == digest p.target && pins.contains ⟨p.target, p.source, digest p.source⟩

def hasRequiredEdges (required : List (String × String)) (pins : List Pin) : Bool :=
  required.all fun (src, dst) => pins.any fun p => p.source == src && p.target == dst

def verifyGraph (required : List (String × String)) (pins : List Pin) (digest : String → String) :
    Bool :=
  hasRequiredEdges required pins && pins.all (reciprocal pins digest)

theorem verifyGraph_iff (required : List (String × String)) (pins : List Pin)
    (digest : String → String) :
    verifyGraph required pins digest = true ↔
      (∀ e ∈ required, ∃ p ∈ pins, p.source = e.1 ∧ p.target = e.2) ∧
      (∀ p ∈ pins, p.digest = digest p.target ∧ ⟨p.target, p.source, digest p.source⟩ ∈ pins) := by
  simp [verifyGraph, hasRequiredEdges, reciprocal, Prod.forall]

theorem reciprocal_digests_iff (pins : List Pin) (digest : String → String) :
    pins.all (reciprocal pins digest) = true ↔
      ∀ p ∈ pins, p.digest = digest p.target ∧ ⟨p.target, p.source, digest p.source⟩ ∈ pins := by
  simp [reciprocal]

/-- Lean `noWs`-sensitive token boundary classifier mirroring `SourcePins.separates`. -/
def isWordChar (c : Char) : Bool :=
  c.isAlphanum || c == '_' || c == '\''

def isLeanAtomEnd (c : Char) : Bool :=
  isWordChar c || [')', ']', '}', '⟩', '»', '"', '\''].contains c

def isLeanTermStart (c : Char) : Bool :=
  isWordChar c || ['(', '[', '{', '⟨', '«', '"'].contains c

def leanSeparates (left right : Char) : Bool :=
  (isWordChar left && isWordChar right) ||
  (right == '[' && isLeanAtomEnd left) ||
  (right == '.' && isLeanAtomEnd left) ||
  (left == '.' && isLeanTermStart right) ||
  (['-', '+', '!', '?', '~'].contains left && isLeanTermStart right) ||
  ((right == '-' || right == '+') && isLeanAtomEnd left) ||
  ((right == '!' || right == '?') && isWordChar left) ||
  (left == '!' && right == '"')

def normalizeLeanLine (s : String) : String :=
  let step := fun (acc : List Char × Bool) (c : Char) =>
    let (out, gap) := acc
    if c.isWhitespace then
      (out, true)
    else
      match out.getLast? with
      | none => ([c], false)
      | some prev =>
        if gap && leanSeparates prev c then
          (out ++ [' ', c], false)
        else
          (out ++ [c], false)
  String.ofList ((s.toList.foldl step ([], false)).1)

structure Buffer where
  slot : Nat

instance : GetElem Buffer Nat Nat (fun _ _ => True) where
  getElem b _ _ := b.slot

instance : CoeFun Buffer (fun _ => List Nat → Nat) where
  coe _ xs := xs.length + 6

theorem lean_noWs_subscript_vs_application_distinct :
    let b : Buffer := ⟨3⟩
    b[0] = 3 ∧
      b [0] = 7 ∧
      b[0] ≠ b [0] ∧
      normalizeLeanLine "xs[0]" ≠ normalizeLeanLine "xs [0]" ∧
      normalizeLeanLine "x.foo" ≠ normalizeLeanLine "x .foo" ∧
      normalizeLeanLine "f -1" ≠ normalizeLeanLine "f - 1" ∧
      normalizeLeanLine "def x := 1" = normalizeLeanLine "def x:=1" := by
  decide

end SableBetterTpsVerify.SourcePin

open SableBetterTpsVerify.SourcePin in
def main : IO Unit := do
  let src : System.FilePath := "../src/test/java/com/moepus/sablebettertps/formal/SourcePins.java"
  let classesDir : System.FilePath := ".lake/build/sourcepins"
  let stampPath : System.FilePath := classesDir / "SourcePins.stamp"
  let mainClass : System.FilePath := classesDir / "com/moepus/sablebettertps/formal/SourcePins.class"
  let sourceText ← IO.FS.readFile src
  let upToDate ← if (← mainClass.pathExists) && (← stampPath.pathExists) then
    pure ((← IO.FS.readFile stampPath) == sourceText)
  else
    pure false
  unless upToDate do
    IO.FS.createDirAll classesDir
    let compile ← IO.Process.output {
      cmd := "javac"
      args := #["-encoding", "UTF-8", "-d", classesDir.toString, src.toString] }
    if compile.exitCode != 0 then throw <| IO.userError (compile.stdout ++ compile.stderr)
    IO.FS.writeFile stampPath sourceText
  let result ← IO.Process.output {
    cmd := "java"
    args := #["-cp", classesDir.toString, "com.moepus.sablebettertps.formal.SourcePins", ".."] }
  if result.exitCode != 0 then throw <| IO.userError result.stderr
  let mut hashes : List (String × String) := []
  let mut pins : List Pin := []
  for line in result.stdout.splitOn "\n" do
    match line.trimAscii.toString.splitOn "\t" with
    | ["source", path, hash] => hashes := (path, hash) :: hashes
    | ["pin", path, target, hash] => pins := ⟨path, target, hash⟩ :: pins
    | [""] => pure ()
    | _ => throw <| IO.userError s!"Invalid source pin record {line}"
  let digest := fun path => (hashes.lookup path).getD ""
  for p in pins do
    unless reciprocal pins digest p do
      throw <| IO.userError s!"Invalid reciprocal digest {p.source} -> {p.target}"
  IO.println s!"Verified {pins.length} source pins across {hashes.length} files."
