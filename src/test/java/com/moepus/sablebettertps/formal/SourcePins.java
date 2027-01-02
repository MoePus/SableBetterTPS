// Formal-Spec: formal/SableBetterTpsVerify/SourcePin.lean sha256:0fa8da50882334ba5fb26e0cbcf511bb01239691e3970e6f4a208ebaa4323b94
package com.moepus.sablebettertps.formal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared lexical digest and wiring verifier used by the JVM and Lean build checks. */
final class SourcePins {
    record Pin(String source, String target, String digest) {}
    record Graph(Path root, Map<String, String> hashes, List<Pin> pins) {}

    private static final String JAVA = "src/main/java/com/moepus/sablebettertps/";
    private static final String TEST = "src/test/java/com/moepus/sablebettertps/formal/";
    private static final String LEAN = "formal/SableBetterTpsVerify/";
    private static final List<String> storageSources = List.of(
            JAVA + "storage/SubLevelStorageEngine.java",
            JAVA + "storage/HoldingMapEngine.java",
            JAVA + "storage/SectorFileStore.java",
            JAVA + "storage/RollbackJournal.java",
            JAVA + "storage/SubLevelCodec.java",
            JAVA + "storage/AsyncSaveScope.java",
            JAVA + "mixin/storage/ServerLevelSaveMixin.java");
    private static final List<String> asyncSources = java.util.stream.Stream.concat(
            storageSources.stream(),
            java.util.stream.Stream.of(JAVA + "storage/ConcurrentChunkStatusQueue.java")).toList();
    private static final List<String> unpackSources = List.of(
            JAVA + "storage/SubLevelStorageEngine.java",
            JAVA + "storage/HoldingMapEngine.java",
            JAVA + "migration/engine/StructureMigrationEngine.java",
            JAVA + "migration/engine/MigrationRecoveryOps.java",
            JAVA + "migration/engine/ChunkSectionMigrator.java",
            JAVA + "migration/vault/InFlightTransferWal.java",
            JAVA + "migration/vault/VaultFileOps.java",
            JAVA + "migration/vault/StructureVaultStore.java");
    private static final List<String> twoPhaseSources = java.util.stream.Stream.concat(
            storageSources.stream(),
            java.util.stream.Stream.of(
                    JAVA + "storage/HoldingPromoter.java",
                    JAVA + "mixin/storage/SubLevelStorageMixin.java",
                    JAVA + "mixin/storage/SubLevelSerializerMixin.java",
                    JAVA + "mixin/storage/SubLevelDataMixin.java",
                    JAVA + "mixin/storage/SubLevelHoldingChunkMixin.java",
                    JAVA + "mixin/storage/SubLevelHoldingChunkMapMixin.java")).toList();
    private static final Map<String, List<String>> required = Map.ofEntries(
            Map.entry(LEAN + "AllocationScope.lean", List.of(
                    JAVA + "assembly/RemovalInFlightAccess.java",
                    JAVA + "assembly/SubLevelAllocationTracker.java",
                    JAVA + "assembly/SubLevelRemovalOps.java",
                    JAVA + "mixin/lifecycle/SubLevelContainerAllocationMixin.java",
                    JAVA + "mixin/lifecycle/SubLevelContainerLifecycleMixin.java",
                    JAVA + "mixin/lifecycle/ServerSubLevelContainerLifecycleMixin.java",
                    JAVA + "mixin/compat/create/SchematicPlacePacketMixin.java")),
            Map.entry(LEAN + "TwoPhaseStorage.lean", twoPhaseSources),
            Map.entry(LEAN + "UnpackCheckpoint.lean", unpackSources),
            Map.entry("formal/tla/UnpackCheckpoint.tla", unpackSources),
            Map.entry("formal/tla/UnpackCheckpoint.cfg", unpackSources),
            Map.entry("formal/tla/CheckpointSave.tla", List.of(
                    JAVA + "storage/SubLevelStorageEngine.java",
                    JAVA + "storage/HoldingMapEngine.java",
                    JAVA + "migration/engine/StructureMigrationEngine.java")),
            Map.entry("formal/tla/CheckpointGate.tla", unpackSources),
            Map.entry("formal/tla/CheckpointRecovery.tla", unpackSources),
            Map.entry("formal/tla/CheckpointRecovery.cfg", unpackSources),
            Map.entry("formal/tla/AsyncTwoPhaseStorage.tla", asyncSources),
            Map.entry("formal/tla/AsyncTwoPhaseStorage.cfg", asyncSources),
            Map.entry(LEAN + "ChunkStatusAndTracking.lean", List.of(
                    JAVA + "storage/ConcurrentChunkStatusQueue.java",
                    JAVA + "tracking/PlayerTrackingPurger.java",
                    JAVA + "storage/SubLevelFootprintTicketTracker.java")),
            Map.entry(LEAN + "PhysicsTicketDelta.lean", List.of(
                    JAVA + "mixin/ticket/PhysicsChunkTicketManagerMixin.java",
                    JAVA + "ticket/PhysicsTicketEngine.java")),
            Map.entry(LEAN + "VoxelMaterialDedup.lean", List.of(
                    JAVA + "mixin/rapier/RapierVoxelColliderBakeryMixin.java",
                    JAVA + "rapier/SectionColliderAccess.java",
                    JAVA + "rapier/TransparentCollisionCallback.java",
                    JAVA + "rapier/VoxelMaterialBakery.java",
                    JAVA + "rapier/VoxelMaterialKey.java",
                    JAVA + "rapier/BodyStates.java",
                    JAVA + "rapier/RapierBridge.java",
                    JAVA + "rapier/RapierPipelineOps.java",
                    JAVA + "mixin/rapier/Rapier3DMixin.java",
                    JAVA + "mixin/rapier/RapierContraptionAccess.java",
                    JAVA + "mixin/rapier/SubLevelPhysicsSystemMixin.java",
                    JAVA + "mixin/rapier/RapierPhysicsPipelineMixin.java")),
            Map.entry(LEAN + "EntityCollisionPrune.lean", List.of(
                    JAVA + "collision/CollisionFrameStack.java",
                    JAVA + "collision/CollisionScratchAccess.java",
                    JAVA + "collision/PlotChunkLookup.java",
                    JAVA + "collision/SubLevelVoxelScan.java",
                    JAVA + "collision/SparseBlockPositions.java",
                    JAVA + "rapier/ScratchPool.java",
                    JAVA + "mixin/collision/SubLevelEntityCollisionMixin.java",
                    JAVA + "mixin/collision/LevelReusedVectorsMixin.java",
                    JAVA + "mixin/collision/LevelPlotMixin.java")),
            Map.entry(LEAN + "TrackingSinglePass.lean", List.of(
                    JAVA + "mixin/tracking/SubLevelTrackingSystemMixin.java",
                    JAVA + "tracking/SubLevelTrackingEngine.java",
                    JAVA + "tracking/PlayerUpdates.java",
                    JAVA + "mixin/tracking/ServerPlayerTrackingMixin.java",
                    JAVA + "tracking/TrackingSyncEventHandler.java")),
            Map.entry(LEAN + "SourcePin.lean", List.of(
                    JAVA + "MixinPlugin.java",
                    JAVA + "MixinFeature.java",
                    TEST + "FormalSourcePinTest.java",
                    TEST + "SourcePins.java")));

    static Graph discover(Path root) throws IOException {
        var hashes = new TreeMap<String, String>();
        var pins = new ArrayList<Pin>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return Set.of(".git", ".gradle", ".lake", "build").contains(dir.getFileName().toString())
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String path = root.relativize(file).toString().replace('\\', '/');
                if (!path.endsWith(".java") && !path.endsWith(".lean") && !path.endsWith(".tla")
                        && !path.endsWith(".cfg")) return FileVisitResult.CONTINUE;
                String source = unbom(Files.readString(file));
                String prefix = path.endsWith(".java") ? "// Formal-Spec:" : path.endsWith(".lean") ? "-- Java-Source:" : "\\* Java-Source:";
                var header = Pattern.compile(Pattern.quote(prefix) + " ([^\\s]+) sha256:([0-9a-f]{64})");
                for (var line : source.lines().takeWhile(l -> l.startsWith(prefix)).toList()) {
                    var match = header.matcher(line);
                    if (!match.matches()) throw new IOException("Invalid pin in " + path + ": " + line);
                    pins.add(new Pin(path, match.group(1), match.group(2)));
                    hashes.computeIfAbsent(path, p -> digest(p, source));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return new Graph(root, hashes, pins);
    }

    private static void requireEdges(Graph graph) {
        for (var group : required.entrySet()) for (var path : group.getValue()) {
            if (graph.pins.stream().noneMatch(pin -> pin.source.equals(path) && pin.target.equals(group.getKey()))) {
                throw new IllegalStateException("Missing required pin " + path + " -> " + group.getKey());
            }
        }
    }

    static void verifyMixinManifest(Path root) {
        Path manifest = root.resolve("src/main/resources/sablebettertps.mixins.json");
        Path mixinDir = root.resolve(JAVA + "mixin");
        if (Files.notExists(manifest) || Files.notExists(mixinDir)) {
            throw new IllegalStateException("Missing mixin manifest or mixin directory under " + root);
        }
        try {
            String compact = compactJson(unbom(Files.readString(manifest)));
            String mixinsKey = "\"mixins\":[";
            int arrStart = compact.indexOf(mixinsKey);
            int openBracket = arrStart < 0 ? -1 : arrStart + mixinsKey.length() - 1;
            int closeBracket = openBracket < 0 ? -1 : compact.indexOf(']', openBracket);
            if (closeBracket < 0) throw new IllegalStateException("Missing mixins array in " + manifest);
            var declared = new LinkedHashSet<String>();
            String arrayBody = compact.substring(openBracket + 1, closeBracket);
            if (!arrayBody.isEmpty()) {
                Matcher m = Pattern.compile("\"([^\"]+)\"").matcher(arrayBody);
                var rebuilt = new StringBuilder();
                while (m.find()) {
                    if (!declared.add(m.group(1))) {
                        throw new IllegalStateException("Duplicate mixin entry " + m.group(1));
                    }
                    if (!rebuilt.isEmpty()) rebuilt.append(',');
                    rebuilt.append('"').append(m.group(1)).append('"');
                }
                if (!arrayBody.contentEquals(rebuilt)) {
                    throw new IllegalStateException("Invalid mixins array syntax in " + manifest);
                }
            }
            String expected = "{\"required\":true,\"minVersion\":\"0.8\","
                    + "\"package\":\"com.moepus.sablebettertps.mixin\","
                    + "\"plugin\":\"com.moepus.sablebettertps.MixinPlugin\","
                    + "\"compatibilityLevel\":\"JAVA_21\","
                    + "\"mixins\":[" + arrayBody + "],"
                    + "\"injectors\":{\"defaultRequire\":1},"
                    + "\"overwrites\":{\"requireAnnotations\":true}}";
            if (!compact.equals(expected)) {
                throw new IllegalStateException("Mixin manifest options altered in " + manifest);
            }
            var onDisk = new TreeSet<String>();
            Files.walkFileTree(mixinDir, new SimpleFileVisitor<>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!file.toString().endsWith(".java")) return FileVisitResult.CONTINUE;
                    String src = Files.readString(file);
                    if (src.contains("@Mixin")) {
                        String rel = mixinDir.relativize(file).toString().replace('\\', '/');
                        onDisk.add(rel.substring(0, rel.length() - ".java".length()).replace('/', '.'));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            if (!new TreeSet<>(declared).equals(onDisk)) {
                throw new IllegalStateException("Mixin manifest mismatch: declared=" + declared + ", onDisk=" + onDisk);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Cannot verify mixin manifest " + manifest, ex);
        }
    }

    private static String compactJson(String s) {
        var sb = new StringBuilder(s.length());
        boolean inString = false, escaped = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                sb.append(c);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else if (!Character.isWhitespace(c)) {
                sb.append(c);
                if (c == '"') inString = true;
            }
        }
        if (inString) throw new IllegalStateException("Unterminated JSON string");
        return sb.toString();
    }

    static void verify(Graph graph) {
        requireEdges(graph);
        verifyMixinManifest(graph.root);
        verifyReciprocal(graph);
    }

    static void verifyReciprocal(Graph graph) {
        for (var pin : graph.pins) {
            var actual = graph.hashes.get(pin.target);
            if (!pin.digest.equals(actual)) throw new IllegalStateException(pin.source + " -> " + pin.target +
                    ": expected " + pin.digest + ", computed " + actual);
            if (!graph.pins.contains(new Pin(pin.target, pin.source, graph.hashes.get(pin.source)))) {
                throw new IllegalStateException("Missing or stale reverse pin " + pin.target + " -> " + pin.source);
            }
        }
    }

    public static void main(String[] args) throws IOException {
        var root = Path.of(args[0]).toAbsolutePath().normalize();
        var graph = discover(root);
        requireEdges(graph);
        verifyMixinManifest(root);
        graph.hashes.forEach((path, hash) -> System.out.println("source\t" + path + "\t" + hash));
        graph.pins.forEach(pin -> System.out.println("pin\t" + pin.source + "\t" + pin.target + "\t" + pin.digest));
    }

    private static String unbom(String s) { return s.startsWith("\ufeff") ? s.substring(1) : s; }

    static String digest(String path, String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(normalize(path, unbom(s)).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new AssertionError(ex); }
    }

    private static boolean word(char c) { return Character.isJavaIdentifierPart(c) || c == '\''; }
    private static boolean operator(char c) { return "+-*/%&|^~!=<>?:.\\@#".indexOf(c) >= 0 || Character.getType(c) == Character.MATH_SYMBOL; }
    private static boolean leanAtomEnd(char c) { return word(c) || ")]}⟩»\"'".indexOf(c) >= 0; }
    private static boolean leanTermStart(char c) { return word(c) || "([{⟨«\"".indexOf(c) >= 0; }

    private static boolean separates(StringBuilder out, char right, boolean lean, boolean tla) {
        char left = out.charAt(out.length() - 1);
        if (word(left) && word(right) || left == '.' && Character.isDigit(right) ||
                Character.isDigit(left) && right == '.') return true;
        if (lean) {
            if (left == '»' || right == '«' || left == '#' && right == '"') return true;
            if (right == '[' && leanAtomEnd(left)) return true;
            if (right == '.' && leanAtomEnd(left) || left == '.' && leanTermStart(right)) return true;
            if ("-+!?~".indexOf(left) >= 0 && leanTermStart(right)) return true;
            if ((right == '-' || right == '+') && leanAtomEnd(left)) return true;
            if ((right == '!' || right == '?') && word(left) || left == '!' && right == '"') return true;
        }
        if (tla && (left == '[' && right == ']' || left == '\\' && word(right))) return true;
        if (tla && (left == '(' && right == '*' || left == '*' && right == ')')) return true;
        if (lean || tla) return operator(left) && operator(right);
        if ((right == '+' || right == '-') && "eEpP".indexOf(left) >= 0 &&
                out.length() > 1 && Character.digit(out.charAt(out.length() - 2), 16) >= 0) return true;
        return switch (left) {
            case '+', '-', '&', '|', '<', '>' -> right == left || right == '=' || left == '-' && right == '>';
            case '/', '*' -> right == '=' || left == '/' && (right == '*' || right == '/');
            case '=', '!', '^', '%' -> right == '=';
            case '.' -> right == '.';
            case ':' -> right == ':';
            default -> false;
        };
    }

    private static String translateJava(String input) {
        var text = new StringBuilder(input.length());
        boolean escaped = false;
        int slashes = 0;
        for (int i = 0; i < input.length();) {
            char c = input.charAt(i++);
            boolean eligible = escaped || (slashes & 1) == 0;
            escaped = c == '\\' && eligible && i < input.length() && input.charAt(i) == 'u';
            if (escaped) {
                while (i < input.length() && input.charAt(i) == 'u') i++;
                if (i + 4 > input.length()) throw new IllegalArgumentException("Incomplete Java Unicode escape");
                int value = 0;
                for (int j = 0; j < 4; j++) {
                    char digit = input.charAt(i++);
                    int n = Character.digit(digit, 16);
                    if (digit > 127 || n < 0) throw new IllegalArgumentException("Invalid Java Unicode escape");
                    value = value * 16 + n;
                }
                c = (char) value;
            }
            text.append(c);
            slashes = c == '\\' ? slashes + 1 : 0;
        }
        return text.toString();
    }

    private static int column(String text, int start, int end) {
        int column = 0;
        for (int i = start; i < end; i++) column += text.charAt(i) == '\t' ? 8 - column % 8 : 1;
        return column;
    }

    private static String normalize(String path, String s) {
        boolean lean = path.endsWith(".lean"), tla = path.endsWith(".tla") || path.endsWith(".cfg");
        if (!lean && !tla) s = translateJava(s);
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        String line = lean ? "--" : tla ? "\\*" : "//";
        String open = lean ? "/-" : tla ? "(*" : "/*", close = lean ? "-/" : tla ? "*)" : "*/";
        var out = new StringBuilder();
        var indent = new StringBuilder();
        boolean start = true, gap = false;
        int depth = 0, lineStart = 0;
        for (int i = 0; i < s.length();) {
            char c = s.charAt(i);
            if (depth > 0 && s.startsWith(close, i)) { depth--; i += 2; continue; }
            if ((depth == 0 || lean || tla) && s.startsWith(open, i)) { depth++; gap = true; i += 2; continue; }
            if (c == '\n') {
                start = gap = true;
                lineStart = i + 1;
                indent.setLength(0);
                i++;
                continue;
            }
            if (depth != 0) { i++; continue; }
            if (s.startsWith(line, i)) {
                while (i < s.length() && s.charAt(i) != '\n') i++;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (start && lean) indent.append(c);
                gap = true;
                i++;
                continue;
            }
            if (start && (lean || tla)) {
                if (!out.isEmpty()) out.append('\n');
                if (tla) out.append(" ".repeat(column(s, lineStart, i)));
                else out.append(indent);
            } else if (gap && !out.isEmpty() && separates(out, c, lean, tla)) out.append(' ');
            if (tla && !start && (s.startsWith("/\\", i) || s.startsWith("\\/", i))) {
                out.append('\0').append(column(s, lineStart, i)).append('\0');
            }
            start = gap = false;
            if (lean && c == '#') {
                int quote = i;
                while (quote < s.length() && s.charAt(quote) == '#') quote++;
                if (quote < s.length() && s.charAt(quote) == '"') {
                    String terminator = "\"" + s.substring(i, quote);
                    int end = s.indexOf(terminator, quote + 1);
                    if (end < 0) throw new IllegalArgumentException("Unterminated raw string in " + path);
                    out.append(s, i, end + terminator.length());
                    i = end + terminator.length();
                    continue;
                }
            }

            boolean prime = lean && i > 0 && word(s.charAt(i - 1));
            String end = null;
            if (!lean && !tla && s.startsWith("\"\"\"", i)) end = "\"\"\"";
            else if (c == '"' || c == '\'' && !tla && !prime) end = String.valueOf(c);
            else if (lean && c == '«') end = "»";
            if (end == null) { out.append(c); i++; continue; }

            int begin = i;
            i += end.length();
            while (i < s.length() && !s.startsWith(end, i)) {
                if (s.charAt(i) == '\\' && !end.equals("»")) i++;
                i++;
            }
            if (i >= s.length()) throw new IllegalArgumentException("Unterminated literal in " + path + " at " + begin);
            i += end.length();
            out.append(s, begin, i);
        }
        if (depth != 0) throw new IllegalArgumentException("Unterminated comment in " + path);
        return out.toString();
    }
}
