package me.naptila.jadxmcp.mcp.internal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Atomically writes an output file via a temporary sibling with fsync and input-overwrite protection.
 */
public final class AtomicFileInstaller {
    private AtomicFileInstaller() {
    }

    public static Result install(Collection<Path> protectedInputs,
                                 Path destination,
                                 boolean overwrite,
                                 PathWriter writer,
                                 PathValidator validator) throws IOException {
        Set<Path> realProtected = new LinkedHashSet<>();
        for (Path protectedPath : protectedInputs) {
            if (protectedPath != null && Files.exists(protectedPath)) {
                realProtected.add(protectedPath.toRealPath());
            }
        }

        Path output = destination.toAbsolutePath().normalize();
        Path fileName = output.getFileName();
        Path parent = output.getParent();
        if (fileName == null || parent == null) {
            throw new IOException("destination must name a file");
        }

        Path realParent = parent.toRealPath();
        if (!Files.isDirectory(realParent) || !Files.isWritable(realParent)) {
            throw new IOException("destination parent is not a writable directory");
        }

        boolean destinationExists = Files.exists(output, LinkOption.NOFOLLOW_LINKS);
        Path comparableOutput = destinationExists
                ? output.toRealPath()
                : realParent.resolve(fileName).normalize();
        if (realProtected.contains(comparableOutput)) {
            throw new IOException("destination resolves to a protected session input file");
        }
        if (destinationExists && !overwrite) {
            throw new FileAlreadyExistsException(output.toString());
        }

        Set<PosixFilePermission> preservedPermissions = null;
        if (destinationExists && !Files.isSymbolicLink(output)) {
            try {
                preservedPermissions = Files.getPosixFilePermissions(output, LinkOption.NOFOLLOW_LINKS);
            } catch (UnsupportedOperationException | IOException ignored) {
                preservedPermissions = null;
            }
        }

        Path temporary = createTempSibling(realParent, fileName.toString());
        boolean installed = false;
        try {
            writer.write(temporary);
            validator.validate(temporary);
            if (preservedPermissions != null) {
                try {
                    Files.setPosixFilePermissions(temporary, preservedPermissions);
                } catch (UnsupportedOperationException | IOException ignored) {
                    // Best-effort on POSIX filesystems.
                }
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }

            if (overwrite) {
                Files.move(
                        temporary,
                        output,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                );
            } else {
                Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE);
            }
            installed = true;
            return new Result(output.toRealPath(), Files.size(output));
        } catch (AtomicMoveNotSupportedException ex) {
            throw new IOException("destination filesystem does not support atomic moves", ex);
        } finally {
            if (!installed) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    public static void validateNonEmptyFile(Path path) throws IOException {
        if (!Files.isRegularFile(path) || !Files.isReadable(path) || Files.size(path) == 0) {
            throw new IOException("output is not a non-empty readable file");
        }
    }

    private static Path createTempSibling(Path parent, String fileName) throws IOException {
        for (int attempt = 0; attempt < 16; attempt++) {
            Path candidate = parent.resolve("." + fileName + "." + UUID.randomUUID() + ".tmp");
            try {
                return Files.createFile(candidate);
            } catch (FileAlreadyExistsException ignored) {
                // Retry with a new UUID.
            }
        }
        return Files.createTempFile(parent, "." + fileName + ".", ".tmp");
    }

    @FunctionalInterface
    public interface PathWriter {
        void write(Path path) throws IOException;
    }

    @FunctionalInterface
    public interface PathValidator {
        void validate(Path path) throws IOException;
    }

    public record Result(Path path, long sizeBytes) {}
}
