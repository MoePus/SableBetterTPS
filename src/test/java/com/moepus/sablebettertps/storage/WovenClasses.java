package com.moepus.sablebettertps.storage;

import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import java.io.*;
import java.lang.reflect.*;
import java.net.URL;
import java.nio.file.Path;
import java.util.*;
import net.neoforged.fml.loading.FMLPaths;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.launch.platform.container.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.transformer.*;
import org.spongepowered.asm.service.*;

/** Runs file and lifecycle fixtures against the game's classes after Sponge applies the shipped config. */
@SuppressWarnings("deprecation")
public final class WovenClasses extends MixinServiceAbstract implements IClassProvider, IClassBytecodeProvider, IGlobalPropertyService {
    private static final ClassLoader parent = WovenClasses.class.getClassLoader();
    private static ClassLoader woven;
    private static IMixinTransformer transformer;
    private final Map<IPropertyKey, Object> properties = new HashMap<>();
    private record Key(String name) implements IPropertyKey {}

    public static synchronized void run(Class<?> suite, String name, Path folder) throws Throwable {
        FMLPaths.loadAbsolutePaths(folder);
        if (woven == null) {
            net.neoforged.fml.loading.LoadingModList.of(List.of(), List.of(), List.of(), List.of(), Map.of());
            net.minecraft.SharedConstants.tryDetectVersion();
            net.minecraft.server.Bootstrap.bootStrap();
            System.setProperty("mixin.service", WovenClasses.class.getName());
            MixinService.boot();
            var singleton = MixinService.class.getDeclaredField("instance");
            singleton.setAccessible(true);
            var global = MixinService.class.getDeclaredField("propertyService");
            global.setAccessible(true);
            var service = (WovenClasses) MixinService.getService();
            global.set(singleton.get(null), service);
            MixinBootstrap.init();
            MixinEnvironment.getDefaultEnvironment().setSide(MixinEnvironment.Side.SERVER);
            transformer = service.getInternal(IMixinTransformerFactory.class).createTransformer();
            MixinExtrasBootstrap.init();
            org.mixinlite.MixinLiteBootstrap.init();
            Mixins.addConfiguration("sablebettertps.mixins.json");
            var startGame = MixinEnvironment.class.getDeclaredMethod("gotoPhase", MixinEnvironment.Phase.class);
            startGame.setAccessible(true);
            startGame.invoke(null, MixinEnvironment.Phase.DEFAULT);
            woven = new ClassLoader(parent) {
                @Override protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                    if (n.equals(WovenClasses.class.getName())) return WovenClasses.class;
                    if (!n.startsWith("dev.ryanhcode.") && !n.startsWith("com.moepus.sablebettertps.")) return super.loadClass(n, resolve);
                    var loaded = findLoadedClass(n);
                    if (loaded != null) return loaded;
                    try (var in = parent.getResourceAsStream(n.replace('.', '/') + ".class")) {
                        if (in == null) throw new ClassNotFoundException(n);
                        byte[] bytes = in.readAllBytes();
                        if (n.startsWith("dev.ryanhcode.")) bytes = transformer.transformClass(MixinEnvironment.getCurrentEnvironment(), n, bytes);
                        if (n.equals(SectorFileStore.class.getName()) || n.equals(RollbackJournal.class.getName()))
                            bytes = interceptForce(bytes);
                        if (n.equals("dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager"))
                            bytes = bridgeTicketAccessTransformers(bytes);
                        if (n.equals("dev.ryanhcode.sable.sublevel.plot.PlotChunkHolder"))
                            bytes = bridgePlotChunkHolderAccessTransformers(bytes);
                        var type = defineClass(n, bytes, 0, bytes.length);
                        if (resolve) resolveClass(type);
                        return type;
                    } catch (IOException ex) { throw new ClassNotFoundException(n, ex); }
                }
            };
        }
        var pruning = woven.loadClass("dev.ryanhcode.sable.SableServerConfig").getField("SUB_LEVEL_STORAGE_PRUNING").get(null);
        HoldingFixture.set(net.neoforged.neoforge.common.ModConfigSpec.ConfigValue.class, pruning, "cachedValue", false);
        var method = woven.loadClass(suite.getName()).getDeclaredMethod(name, Path.class);
        method.setAccessible(true);
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        thread.setContextClassLoader(woven);
        try { method.invoke(null, folder); }
        catch (InvocationTargetException ex) { throw ex.getCause(); }
        finally { thread.setContextClassLoader(previous); }
    }

    public static ClassNode bytecode(Class<?> target) throws IOException {
        var node = new ClassNode();
        String name = target.getName();
        try (var in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
            var bytes = transformer.transformClass(MixinEnvironment.getCurrentEnvironment(), name, in.readAllBytes());
            new ClassReader(bytes).accept(node, 0);
        }
        return node;
    }

    public static net.minecraft.server.level.ServerLevel saveReceiver() throws Exception {
        String target = "net/minecraft/server/level/ServerLevel";
        String name = target + "SaveFixture";
        var node = bytecode(net.minecraft.server.level.ServerLevel.class);
        var writer = new ClassWriter(0);
        writer.visit(node.version, Opcodes.ACC_PUBLIC, name, null, target, null);
        var names = new HashSet<String>();
        names.add("save");
        var wrapper = node.methods.stream().filter(m -> m.name.equals("save")).findFirst().orElseThrow();
        for (var insn : wrapper.instructions) if (insn instanceof MethodInsnNode call && call.owner.equals(target))
            names.add(call.name);
        var mapping = new org.objectweb.asm.commons.SimpleRemapper(target, name);
        for (var m : node.methods) if (names.contains(m.name)) {
            var mv = writer.visitMethod(m.access, m.name, m.desc, null, null);
            m.accept(new org.objectweb.asm.commons.MethodRemapper(mv, mapping));
        }
        writer.visitEnd();
        var type = new ClassLoader(woven) {
            Class<?> define(byte[] bytes) { return defineClass(name.replace('/', '.'), bytes, 0, bytes.length); }
        }.define(writer.toByteArray());
        return (net.minecraft.server.level.ServerLevel) HoldingFixture.bare(type);
    }

    private static byte[] interceptForce(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        for (var method : node.methods) for (var instruction : method.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals("java/nio/channels/FileChannel")
                    && call.name.equals("force")) {
                var hook = new InsnList();
                hook.add(new LdcInsnNode(method.name));
                hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, org.objectweb.asm.Type.getInternalName(AsyncMultiThreadedSaveTest.class),
                        "beforeForce", "(Ljava/lang/String;)V", false));
                method.instructions.insertBefore(call, hook);
            }
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    public static <T> net.minecraft.server.level.Ticket<T> newTicket(
            net.minecraft.server.level.TicketType<T> type, int level, T key) {
        try {
            var ctor = net.minecraft.server.level.Ticket.class.getDeclaredConstructor(
                    net.minecraft.server.level.TicketType.class, int.class, Object.class);
            ctor.setAccessible(true);
            @SuppressWarnings("unchecked")
            var ticket = (net.minecraft.server.level.Ticket<T>) ctor.newInstance(type, level, key);
            return ticket;
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    public static void addDistanceTicket(net.minecraft.server.level.DistanceManager dm, long pos,
                                         net.minecraft.server.level.Ticket<?> ticket) {
        try {
            var m = net.minecraft.server.level.DistanceManager.class.getDeclaredMethod(
                    "addTicket", long.class, net.minecraft.server.level.Ticket.class);
            m.setAccessible(true);
            m.invoke(dm, pos, ticket);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    public static void removeDistanceTicket(net.minecraft.server.level.DistanceManager dm, long pos,
                                            net.minecraft.server.level.Ticket<?> ticket) {
        try {
            var m = net.minecraft.server.level.DistanceManager.class.getDeclaredMethod(
                    "removeTicket", long.class, net.minecraft.server.level.Ticket.class);
            m.setAccessible(true);
            m.invoke(dm, pos, ticket);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    public static net.minecraft.server.level.TickingTracker tickingTracker(
            net.minecraft.server.level.DistanceManager dm) {
        try {
            var f = net.minecraft.server.level.DistanceManager.class.getDeclaredField("tickingTicketsTracker");
            f.setAccessible(true);
            return (net.minecraft.server.level.TickingTracker) f.get(dm);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    public static void setChunkHolderField(net.minecraft.server.level.ChunkHolder holder, Object value, String name) {
        try {
            var f = net.minecraft.server.level.ChunkHolder.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(holder, value);
        } catch (ReflectiveOperationException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static byte[] bridgePlotChunkHolderAccessTransformers(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        String owner = org.objectweb.asm.Type.getInternalName(WovenClasses.class);
        for (var method : node.methods) {
            for (var insn : method.instructions.toArray()) {
                if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                        && (field.owner.equals("net/minecraft/server/level/ChunkHolder")
                            || field.owner.equals("dev/ryanhcode/sable/sublevel/plot/PlotChunkHolder"))
                        && (field.name.equals("tickingChunkFuture")
                            || field.name.equals("entityTickingChunkFuture")
                            || field.name.equals("fullChunkFuture")
                            || field.name.equals("wasAccessibleSinceLastSave"))) {
                    var replacement = new InsnList();
                    replacement.add(new LdcInsnNode(field.name));
                    replacement.add(new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "setChunkHolderField",
                            "(Lnet/minecraft/server/level/ChunkHolder;Ljava/lang/Object;Ljava/lang/String;)V", false));
                    method.instructions.insertBefore(field, replacement);
                    method.instructions.remove(field);
                }
            }
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] bridgeTicketAccessTransformers(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        String owner = org.objectweb.asm.Type.getInternalName(WovenClasses.class);
        for (var method : node.methods) {
            for (var insn : method.instructions.toArray()) {
                if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW
                        && type.desc.equals("net/minecraft/server/level/Ticket")
                        && type.getNext() != null && type.getNext().getOpcode() == Opcodes.DUP) {
                    method.instructions.remove(type.getNext());
                    method.instructions.remove(type);
                } else if (insn instanceof MethodInsnNode call) {
                    if (call.getOpcode() == Opcodes.INVOKESPECIAL
                            && call.owner.equals("net/minecraft/server/level/Ticket")
                            && call.name.equals("<init>")) {
                        method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "newTicket",
                                "(Lnet/minecraft/server/level/TicketType;ILjava/lang/Object;)Lnet/minecraft/server/level/Ticket;", false));
                    } else if (call.owner.equals("net/minecraft/server/level/DistanceManager")
                            && (call.name.equals("addTicket") || call.name.equals("removeTicket"))
                            && call.desc.equals("(JLnet/minecraft/server/level/Ticket;)V")) {
                        String bridge = call.name.equals("addTicket") ? "addDistanceTicket" : "removeDistanceTicket";
                        method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, owner, bridge,
                                "(Lnet/minecraft/server/level/DistanceManager;JLnet/minecraft/server/level/Ticket;)V", false));
                    }
                } else if (insn instanceof FieldInsnNode fld && fld.getOpcode() == Opcodes.GETFIELD
                        && fld.owner.equals("net/minecraft/server/level/DistanceManager")
                        && fld.name.equals("tickingTicketsTracker")) {
                    method.instructions.set(fld, new MethodInsnNode(Opcodes.INVOKESTATIC, owner, "tickingTracker",
                            "(Lnet/minecraft/server/level/DistanceManager;)Lnet/minecraft/server/level/TickingTracker;", false));
                }
            }
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    @Override public String getName() { return "JUnit"; }
    @Override protected org.spongepowered.asm.logging.ILogger createLogger(String name) {
        return new org.spongepowered.asm.logging.LoggerAdapterConsole(name);
    }
    @Override public boolean isValid() { return true; }
    @Override public IClassProvider getClassProvider() { return this; }
    @Override public IClassBytecodeProvider getBytecodeProvider() { return this; }
    @Override public ITransformerProvider getTransformerProvider() { return null; }
    @Override public IClassTracker getClassTracker() { return null; }
    @Override public IMixinAuditTrail getAuditTrail() { return null; }
    @Override public Collection<String> getPlatformAgents() { return List.of(); }
    @Override public IContainerHandle getPrimaryContainer() { return new ContainerHandleVirtual("JUnit"); }
    @Override public InputStream getResourceAsStream(String path) { return parent.getResourceAsStream(path); }
    @Override public URL[] getClassPath() { return new URL[0]; }
    @Override public Class<?> findClass(String n) throws ClassNotFoundException { return findClass(n, false); }
    @Override public Class<?> findClass(String n, boolean init) throws ClassNotFoundException { return Class.forName(n, init, parent); }
    @Override public Class<?> findAgentClass(String n, boolean init) throws ClassNotFoundException { return findClass(n, init); }
    @Override public ClassNode getClassNode(String n) throws IOException, ClassNotFoundException { return getClassNode(n, false); }
    @Override public ClassNode getClassNode(String n, boolean transform) throws IOException, ClassNotFoundException {
        return getClassNode(n, transform, ClassReader.EXPAND_FRAMES);
    }
    @Override public ClassNode getClassNode(String n, boolean transform, int flags) throws IOException, ClassNotFoundException {
        try (var in = getResourceAsStream(n.replace('.', '/') + ".class")) {
            if (in == null) throw new ClassNotFoundException(n);
            var node = new ClassNode();
            new ClassReader(in).accept(node, flags);
            return node;
        }
    }
    @Override public IPropertyKey resolveKey(String n) { return new Key(n); }
    @Override public void setProperty(IPropertyKey k, Object value) { properties.put(k, value); }
    @Override @SuppressWarnings("unchecked") public <T> T getProperty(IPropertyKey k) { return (T) properties.get(k); }
    @Override @SuppressWarnings("unchecked") public <T> T getProperty(IPropertyKey k, T def) { return (T) properties.getOrDefault(k, def); }
    @Override public String getPropertyString(IPropertyKey k, String def) { return getProperty(k, def); }
}
