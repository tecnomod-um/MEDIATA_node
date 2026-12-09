package org.taniwha.service.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.taniwha.dto.CleaningTransactionDTO.*;
import org.taniwha.model.FileCategory;
import org.taniwha.privacy.DiscoveryDatasetVersion;
import org.taniwha.service.DataCleaningService;
import org.taniwha.service.FileService;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Durable node participant. Prepared/applied versions remain fenced until the coordinator's decision. */
@Service
public class CleaningTransactionStore {
    public enum State { PREPARING, PREPARED, APPLYING, APPLIED, COMMITTING, COMMITTED, ABORTING, ABORTED, FAILED }
    public record Entry(String source, String output, boolean existed, String beforeVersion,
                        DataCleaningService.PreparedOutput prepared) { }
    public record Journal(String transactionId, String actor, String requestHash, State state, List<Entry> entries, String updatedAt) { }
    private final Path root;
    private final FileService files;
    private final DataCleaningService cleaning;
    private final CleaningTransactionFence fence;
    private final ObjectMapper json;

    public CleaningTransactionStore(@Value("${app.path}") String base, FileService files, DataCleaningService cleaning,
                                    CleaningTransactionFence fence, ObjectMapper json) throws IOException {
        this.root = Path.of(base).toAbsolutePath().normalize().resolve("cleaning-transactions/journals");
        this.files = files; this.cleaning = cleaning; this.fence = fence; this.json = json;
        Files.createDirectories(root);
        privateDirectory(root.getParent()); privateDirectory(root);
        org.taniwha.util.DurableFiles.forceDirectory(root.getParent());
        org.taniwha.util.DurableFiles.forceDirectory(root.getParent().getParent());
    }

    @PostConstruct public synchronized void recoverFences() throws IOException {
        try (var directories = Files.list(root)) {
            for (Path directory : directories.filter(Files::isDirectory).toList()) {
                Journal journal = read(directory);
                if (journal != null && terminal(journal.state())) fence.release(journal.transactionId());
                else if (journal != null && (fence.owns(journal.transactionId()) || journal.state() == State.APPLYING
                        || journal.state() == State.APPLIED || journal.state() == State.COMMITTING)) fence.acquire(journal.transactionId());
            }
        }
    }

    public synchronized Status prepare(String transaction, String actor, String hash, Prepare request) throws Exception {
        Path directory = directory(transaction);
        Journal previous = read(directory);
        if (previous != null) {
            owner(previous, actor);
            if (previous.requestHash() != null && !previous.requestHash().equals(hash)) throw new IllegalArgumentException("Transaction input changed.");
            return status(previous);
        }
        if (request == null || request.files() == null || request.files().isEmpty() || request.files().size() > 100)
            throw new IllegalArgumentException("A cleaning participant requires 1 to 100 files.");
        var names = new HashSet<String>();
        for (var file : request.files()) {
            if (file == null || file.name() == null || !file.name().matches("[^/\\\\]{1,250}")
                    || file.sourceVersion() == null || !file.sourceVersion().matches("[0-9a-f]{64}") || file.options() == null
                    || !names.add(file.name())) throw new IllegalArgumentException("Invalid or duplicated cleaning file.");
        }
        Files.createDirectories(directory); privateDirectory(directory);
        org.taniwha.util.DurableFiles.forceDirectory(root);
        Journal journal = save(directory, new Journal(transaction, actor, hash, State.PREPARING, List.of(), Instant.now().toString()));
        var entries = new ArrayList<Entry>();
        try {
            fence.acquire(transaction);
            for (int index = 0; index < request.files().size(); index++) {
                int slot = index; var file = request.files().get(index);
                Entry entry = fence.internal(() -> {
                    Path source = files.resolveExistingFilePath(FileCategory.DATASETS, file.name());
                    if (Files.isSymbolicLink(source) || !DiscoveryDatasetVersion.fingerprint(source).equals(file.sourceVersion()))
                        throw new IllegalArgumentException("Dataset changed since validation. Retry the complete cleaning selection.");
                    String lower = file.name().toLowerCase(Locale.ROOT);
                    if (!lower.endsWith(".csv") && !lower.endsWith(".xlsx")) throw new IllegalArgumentException("Cleaning supports CSV and XLSX only.");
                    String outputName = lower.endsWith(".csv") ? file.name() : file.name().substring(0,file.name().length()-5) + "_cleaned.csv";
                    Path output = source.resolveSibling(outputName);
                    if (entries.stream().anyMatch(other -> other.output().equals(outputName)) || names.contains(outputName) && !outputName.equals(file.name()))
                        throw new IllegalArgumentException("Cleaning outputs overlap within this batch.");
                    if (Files.isSymbolicLink(output)) throw new IllegalArgumentException("Symbolic cleaning outputs are not supported.");
                    boolean existed = Files.exists(output);
                    String before = existed ? DiscoveryDatasetVersion.fingerprint(output) : null;
                    if (existed) {
                        Path backup = directory.resolve(slot + ".before");
                        Files.copy(output, backup, StandardCopyOption.REPLACE_EXISTING); force(backup);
                        if (!DiscoveryDatasetVersion.fingerprint(backup).equals(before) || !DiscoveryDatasetVersion.fingerprint(output).equals(before))
                            throw new IllegalArgumentException("Dataset changed while its rollback copy was being prepared.");
                    }
                    Path staged = directory.resolve(slot + ".csv");
                    var prepared = cleaning.prepareOutput(source, staged, file.options(), true);
                    if (!prepared.sourceVersion().equals(file.sourceVersion())) throw new IllegalArgumentException("Dataset version changed.");
                    if (prepared.outputVersion() != null) force(staged);
                    return new Entry(file.name(), outputName, existed, before, prepared);
                });
                entries.add(entry);
                journal = save(directory, new Journal(transaction, actor, hash, State.PREPARING, List.copyOf(entries), Instant.now().toString()));
            }
            journal = save(directory, new Journal(transaction, actor, hash, State.PREPARED, List.copyOf(entries), Instant.now().toString()));
            return status(journal);
        } catch (Exception failure) {
            save(directory, new Journal(transaction, actor, hash, State.FAILED, List.copyOf(entries), Instant.now().toString()));
            throw failure;
        }
    }

    public synchronized Status action(String transaction, String actor, String action) throws Exception {
        Path directory = directory(transaction); Journal journal = read(directory);
        if (journal == null) {
            if (!action.equals("abort")) throw new IllegalArgumentException("Unknown cleaning transaction.");
            Files.createDirectories(directory); privateDirectory(directory);
            journal = save(directory, new Journal(transaction, actor, null, State.ABORTING, List.of(), Instant.now().toString()));
        }
        owner(journal, actor);
        if (action.equals("status")) return status(journal);
        if (action.equals("apply")) {
            if (journal.state() == State.APPLIED || journal.state() == State.COMMITTED) return status(journal);
            if (journal.state() != State.PREPARED && journal.state() != State.APPLYING) throw new IllegalArgumentException("Cleaning transaction cannot be applied in its current state.");
            journal = transition(directory, journal, State.APPLYING);
            fence.acquire(transaction);
            Journal applying = journal;
            fence.internal(() -> {
                for (int index = 0; index < applying.entries().size(); index++) {
                    Entry entry = applying.entries().get(index);
                    if (entry.prepared().outputVersion() == null) continue;
                    Path source = files.resolveDatasetFilePath(entry.source()); Path output = source.resolveSibling(entry.output());
                    if (!source.equals(output) && !DiscoveryDatasetVersion.fingerprint(source).equals(entry.prepared().sourceVersion()))
                        throw new IllegalStateException("Cleaning source changed after preparation.");
                    String current = fingerprint(output);
                    if (entry.prepared().outputVersion().equals(current)) continue;
                    if (!Objects.equals(current, entry.beforeVersion())) throw new IllegalStateException("Cleaning output changed while the transaction was prepared.");
                    cleaning.installPrepared(source, directory.resolve(index + ".csv"), output, entry.prepared(), transaction, true);
                }
                return null;
            });
            return status(transition(directory, journal, State.APPLIED));
        }
        if (action.equals("commit")) {
            if (journal.state() == State.COMMITTED) { fence.release(transaction); return status(journal); }
            if (journal.state() != State.APPLIED && journal.state() != State.COMMITTING) throw new IllegalArgumentException("Only applied transactions can commit.");
            Journal committing = journal;
            fence.internal(() -> {
                for (Entry entry : committing.entries()) {
                    if (entry.prepared().outputVersion() == null) continue;
                    Path source = files.resolveDatasetFilePath(entry.source());
                    if (!entry.prepared().outputVersion().equals(fingerprint(source.resolveSibling(entry.output()))))
                        throw new IllegalStateException("Applied output changed; commit is waiting for reconciliation.");
                }
                return null;
            });
            journal = transition(directory, journal, State.COMMITTING);
            journal = transition(directory, journal, State.COMMITTED);
            fence.release(transaction);
            return status(journal);
        }
        if (action.equals("abort")) {
            if (journal.state() == State.COMMITTED || journal.state() == State.COMMITTING) throw new IllegalArgumentException("A committed cleaning transaction cannot roll back.");
            if (journal.state() == State.ABORTED) { fence.release(transaction); return status(journal); }
            journal = transition(directory, journal, State.ABORTING);
            Journal aborting = journal;
            fence.internal(() -> {
                for (int index = 0; index < aborting.entries().size(); index++) {
                    Entry entry = aborting.entries().get(index);
                    Path source = files.resolveDatasetFilePath(entry.source()); Path output = source.resolveSibling(entry.output());
                    String current = fingerprint(output);
                    if (Objects.equals(current, entry.beforeVersion())) continue;
                    if (entry.prepared().outputVersion() == null || !entry.prepared().outputVersion().equals(current))
                        throw new IllegalStateException("Rollback is waiting for reconciliation of an externally changed file.");
                    if (entry.existed()) {
                        Path backup = directory.resolve(index + ".before");
                        if (!DiscoveryDatasetVersion.fingerprint(backup).equals(entry.beforeVersion())) throw new IllegalStateException("Rollback copy is unavailable.");
                        DataCleaningService.installAtomically(backup, output);
                    } else {
                        Files.delete(output);
                        org.taniwha.util.DurableFiles.forceDirectory(output.getParent());
                    }
                }
                return null;
            });
            journal = transition(directory, journal, State.ABORTED);
            fence.release(transaction);
            return status(journal);
        }
        throw new IllegalArgumentException("Unknown cleaning action.");
    }

    private boolean terminal(State state) { return state == State.COMMITTED || state == State.ABORTED; }
    private Status status(Journal journal) { return new Status(journal.transactionId(), journal.state().name()); }
    private Path directory(String transaction) { return root.resolve(UUID.fromString(transaction).toString()); }
    private void owner(Journal journal, String actor) { if (!Objects.equals(journal.actor(), actor)) throw new org.springframework.security.access.AccessDeniedException("Transaction owner mismatch."); }
    private Journal transition(Path directory, Journal journal, State state) throws IOException {
        return save(directory, new Journal(journal.transactionId(),journal.actor(),journal.requestHash(),state,journal.entries(),Instant.now().toString()));
    }
    private Journal read(Path directory) throws IOException {
        Path journal = directory.resolve("journal.json");
        if (!Files.exists(journal) && fence.owns(directory.getFileName().toString())) throw new IOException("Cleaning journal is missing; manual reconciliation is required.");
        return Files.exists(journal) ? json.readValue(journal.toFile(), Journal.class) : null;
    }
    private Journal save(Path directory, Journal journal) throws IOException {
        Path temporary = Files.createTempFile(directory, "journal-", ".tmp");
        try {
            json.writeValue(temporary.toFile(), journal); force(temporary);
            Files.move(temporary, directory.resolve("journal.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            org.taniwha.util.DurableFiles.forceDirectory(directory);
            org.taniwha.util.DurableFiles.forceDirectory(directory.getParent());
            return journal;
        } finally { Files.deleteIfExists(temporary); }
    }
    private static String fingerprint(Path path) throws IOException { return Files.exists(path) ? DiscoveryDatasetVersion.fingerprint(path) : null; }
    private static void force(Path path) throws IOException { try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) { channel.force(true); } }
    private static void privateDirectory(Path directory) throws IOException {
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) Files.setPosixFilePermissions(directory, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
    }
}
