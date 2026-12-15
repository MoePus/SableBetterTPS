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

    static void deleteDurable(Path path) throws IOException {
        if (Files.deleteIfExists(path)) {
            syncDirectory(path.getParent());
        }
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
