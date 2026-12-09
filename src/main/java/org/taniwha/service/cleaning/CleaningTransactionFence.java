package org.taniwha.service.cleaning;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.Callable;

/** Durable node-wide visibility barrier while a distributed cleaning batch is unresolved. */
@Component
public class CleaningTransactionFence {
    private final Path directory;
    private final ThreadLocal<Boolean> internal = ThreadLocal.withInitial(() -> false);
    private final java.util.concurrent.locks.ReentrantReadWriteLock visibility = new java.util.concurrent.locks.ReentrantReadWriteLock(true);

    public CleaningTransactionFence(@Value("${app.path}") String base) throws IOException {
        directory = Path.of(base).toAbsolutePath().normalize().resolve("cleaning-transactions/fences");
        Files.createDirectories(directory);
        org.taniwha.util.DurableFiles.forceDirectory(directory.getParent());
    }

    public void acquire(String transaction) throws IOException {
        visibility.writeLock().lock();
        try { acquireMarker(transaction); }
        finally { visibility.writeLock().unlock(); }
    }

    private void acquireMarker(String transaction) throws IOException {
        String id = java.util.UUID.fromString(transaction).toString();
        Path own = directory.resolve(id);
        try (var entries = Files.list(directory)) {
            if (entries.anyMatch(path -> !path.equals(own))) throw new Busy();
        }
        try { Files.writeString(own, id, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC); }
        catch (FileAlreadyExistsException sameTransaction) { /* Idempotent retry. */ }
        org.taniwha.util.DurableFiles.forceDirectory(directory);
        try (var entries = Files.list(directory)) {
            if (entries.anyMatch(path -> !path.equals(own))) throw new Busy();
        }
    }

    public void release(String transaction) throws IOException {
        Files.deleteIfExists(directory.resolve(java.util.UUID.fromString(transaction).toString()));
        org.taniwha.util.DurableFiles.forceDirectory(directory);
    }

    public boolean owns(String transaction) { return Files.exists(directory.resolve(java.util.UUID.fromString(transaction).toString())); }

    public boolean blocked() {
        if (internal.get()) return false;
        try (var entries = Files.list(directory)) { return entries.findAny().isPresent(); }
        catch (IOException unavailable) { return true; }
    }

    public void check() { if (blocked()) throw new Busy(); }

    public Access publicAccess() {
        visibility.readLock().lock();
        try { check(); return new Access(); }
        catch (RuntimeException denied) { visibility.readLock().unlock(); throw denied; }
    }

    public final class Access implements AutoCloseable {
        private Access() { }
        @Override public void close() { visibility.readLock().unlock(); }
    }

    public <T> T internal(Callable<T> action) throws Exception {
        boolean previous = internal.get();
        internal.set(true);
        try { return action.call(); }
        finally { if (previous) internal.set(true); else internal.remove(); }
    }

    public static final class Busy extends RuntimeException {
        public Busy() { super("Datasets are temporarily unavailable while a cleaning transaction is being resolved."); }
    }
}
