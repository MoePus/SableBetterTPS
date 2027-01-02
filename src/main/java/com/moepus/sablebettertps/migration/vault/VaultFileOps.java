// Formal-Spec: formal/tla/CheckpointGate.tla sha256:38e5f46631923f53e10827cc4f2d43dd4df5ede70b85facf620c8675e0f026f5
// Formal-Spec: formal/tla/CheckpointRecovery.cfg sha256:68a5b0fe0db0afc24876db1b432489f05095d4fd6d57dd60ccc795b58119961b
// Formal-Spec: formal/tla/CheckpointRecovery.tla sha256:c69f69d7b5c271da0e5371cdce157de58e9f129dfcb0c58cfe9ecf782575488e
// Formal-Spec: formal/tla/UnpackCheckpoint.cfg sha256:5321a80fdadc24a30f3fed21b6d5ae6c52fd6f52e1546ff8669930ee9ad1ad96
// Formal-Spec: formal/tla/UnpackCheckpoint.tla sha256:e7f555f4711be10a405aecd4db605819c35080514d91863d054ab733a38946e2
// Formal-Spec: formal/SableBetterTpsVerify/UnpackCheckpoint.lean sha256:07f20d614409c8674ea5173303ac43a0a639d51648fc096f844f123959525066
package com.moepus.sablebettertps.migration.vault;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

/**
 * Low-level atomic file persistence and SHA-256 helpers shared by the vault store and WAL.
 */
final class VaultFileOps {
    private VaultFileOps() {}

    static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest unavailable", ex);
        }
    }

    static byte[] sha256(int version, byte[] payload) {
        MessageDigest md = newSha256();
        ByteBuffer meta = ByteBuffer.allocate(8);
        meta.putInt(version);
        meta.putInt(payload.length);
        meta.flip();
        md.update(meta);
        md.update(payload);
        return md.digest();
    }

    static void writeAtomic(Path target, byte[] data) throws IOException {
        Path parent = target.getParent();
        if (parent != null && Files.notExists(parent)) {
            Files.createDirectories(parent);
            syncDirectory(parent.getParent());
        }
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(tmp, CREATE, TRUNCATE_EXISTING, WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(data);
                while (buf.hasRemaining()) {
                    int written = channel.write(buf);
                    if (written <= 0) {
                        throw new IOException("Incomplete write to " + tmp);
                    }
                }
                channel.force(true);
            }
            moveAtomic(tmp, target);
        } catch (Throwable ex) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    static void moveAtomic(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
        syncDirectory(to.getParent());
    }

    static boolean deleteDurable(Path path) throws IOException {
        boolean deleted = Files.deleteIfExists(path);
        if (deleted) syncDirectory(path.getParent());
        return deleted;
    }

    static void syncDirectory(Path dir) throws IOException {
        if (dir == null || File.separatorChar == '\\' || Files.notExists(dir)) {
            return;
        }
        try (FileChannel channel = FileChannel.open(dir, READ)) {
            channel.force(true);
        } catch (IOException ignored) {
            // Some virtual or read-only filesystems do not support directory fsync.
        }
    }
}
