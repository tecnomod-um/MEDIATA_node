package org.taniwha.privacy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Durable, shared release history for one Java node. Lock and commit precede disclosure. */
@Component
public class DiscoveryQueryLedger {
    public static final String BLOCKED = "Statistics withheld by disclosure controls.";
    private static final Logger logger = LoggerFactory.getLogger(DiscoveryQueryLedger.class);
    private static final Map<Path, Object> LOCKS = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path datasets, directory, registryFile;
    private final boolean enabled;
    @Autowired(required = false)
    private org.taniwha.service.cleaning.CleaningTransactionFence cleaningFence;

    public DiscoveryQueryLedger(String basePath) throws IOException {
        this(basePath, true);
    }

    @Autowired
    public DiscoveryQueryLedger(@Value("${app.path}") String basePath,
                                @Value("${discovery.history.enabled:true}") boolean enabled) throws IOException {
        this.enabled = enabled;
        Path base = Paths.get(basePath).toAbsolutePath().normalize();
        datasets = base.resolve("datasets"); directory = base.resolve("discovery-privacy");
        registryFile = directory.resolve("registry.json");
        if (!enabled) {
            logger.warn("Discovery query history is disabled. Use only isolated nodes with synthetic data.");
            return;
        }
        Files.createDirectories(datasets); Files.createDirectories(directory);
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) Files.setPosixFilePermissions(directory,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        locked(() -> {
            if (!Files.exists(registryFile)) {
                if (Files.exists(directory.resolve("initialised"))) throw new DiscoveryDisclosureBlockedException();
                write(registryFile, new DiscoveryLedgerRegistry(new HashMap<>(), new HashSet<>()));
                Files.writeString(directory.resolve("initialised"), "1", StandardOpenOption.CREATE_NEW);
            } else readRegistry();
            return null;
        });
    }

    public DiscoveryDatasetVersion begin(Path path) {
        if (cleaningFence != null) cleaningFence.check();
        if (!enabled) return null;
        try {
            Path real = checkedPath(path);
            if (!supportedDataset(real.getFileName().toString())) throw blocked("unsupported-dataset");
            String key = pathKey(real), content = digest(real);
            return locked(() -> {
                DiscoveryLedgerRegistry registry = readRegistry();
                String previous = registry.paths().get(key);
                if (previous != null && (previous.matches("[0-9a-f]{64}") || registry.initialised().contains(previous)) && !content.equals(previous)
                        && !Files.exists(transition(key, previous, content))
                        && !Files.exists(transition(key, content, previous))) throw blocked("untracked-dataset-modification");
                registry.paths().put(key, content);
                if (!content.equals(previous)) {
                    write(registryFile, registry);
                    logger.info("Discovery dataset version recorded: pathId={} previous={} current={}", key, previous, content);
                }
                return new DiscoveryDatasetVersion(real, key, content);
            });
        } catch (IOException e) { throw blocked("dataset-or-registry-unavailable"); }
    }

    public <T> T release(DiscoveryDatasetVersion version, int rows, BitSet selected, Function<CohortPartition, T> action) {
        if (cleaningFence != null) cleaningFence.check();
        // Do not distinguish an absent cohort from a protected one-to-five-record cohort.
        if (selected.cardinality() < org.taniwha.util.AggregateDisclosure.MIN_COUNT) throw blocked("cohort-below-minimum");
        if (version == null) {
            if (enabled) throw blocked("missing-dataset-version");
            return action.apply(checkCohort(new int[rows], selected));
        }
        try {
            return locked(() -> {
                if (cleaningFence != null) cleaningFence.check();
                DiscoveryLedgerRegistry registry = readRegistry();
                if (!Objects.equals(registry.paths().get(version.pathKey()), version.contentKey())
                        || !digest(version.path()).equals(version.contentKey())) throw blocked("dataset-changed-during-analysis");
                Family family = family(version.contentKey(), rows);
                boolean cleaned = !family.root().equals(version.contentKey());
                Path blockedVersion = directory.resolve("blocked-" + version.contentKey());
                if (Files.exists(blockedVersion) && !(cleaned && complementOnlyBlock(blockedVersion)))
                    throw blocked("inherited-history-unavailable");
                if (cleaned) return releaseCleanedVersion(registry, version, rows, selected, action);
                int[] rootLabels = transformationLabels(registry, family.root(), family.rootRows());
                CohortPartition rootPartition = checkCohort(rootLabels, expand(family, selected));
                CohortPartition partition = new CohortPartition(project(rootPartition.labels(), family.members()));
                T response = action.apply(partition);
                if (!rootPartition.allow(partition.cells().stream().map(cell -> expand(family, cell)).toList()))
                    throw blocked("query-overlaps-version-history");
                // Detect in-place changes during calculation, before writing or returning any response.
                if (!digest(version.path()).equals(version.contentKey())) throw blocked("dataset-changed-during-analysis");
                write(directory.resolve(family.root() + ".json"), new DiscoveryLedgerState(family.rootRows(), rootPartition.labels()));
                registry.initialised().add(family.root()); write(registryFile, registry);
                return response;
            });
        } catch (IOException | IllegalArgumentException e) { throw blocked("query-history-read-or-write-failed"); }
    }

    private <T> T releaseCleanedVersion(DiscoveryLedgerRegistry registry, DiscoveryDatasetVersion version,
                                       int rows, BitSet selected, Function<CohortPartition, T> action) throws IOException {
        // Cleaning history is retained, but removed rows are not part of this version's disclosure population.
        String scope = "cleaned-v2-" + version.contentKey();
        CohortPartition partition = checkCohort(transformationLabels(registry, scope, rows), selected);
        T response = action.apply(partition);
        if (!digest(version.path()).equals(version.contentKey())) throw blocked("dataset-changed-during-analysis");
        write(directory.resolve(scope + ".json"), new DiscoveryLedgerState(rows, partition.labels()));
        registry.initialised().add(scope);
        write(registryFile, registry);
        return response;
    }

    private boolean complementOnlyBlock(Path file) throws IOException {
        return Files.readString(file).equals("protected-version-difference");
    }

    @FunctionalInterface
    public interface Install { void run() throws IOException; }

    /** Preserve modification lineage and earlier query history without treating removed rows as retained patients. */
    public void installCleanedVersion(Path source, String expectedVersion, int inputRows, int[] retained, int[] changed,
                                      Path output, Path staged, String transaction, Install install) throws IOException {
        if (!DiscoveryDatasetVersion.fingerprint(source).equals(expectedVersion)) throw blocked("dataset-changed-before-cleaning");
        if (!enabled) { install.run(); return; }
        Path real = checkedPath(source);
        Path target = output.toAbsolutePath().normalize();
        if (!target.startsWith(datasets.toRealPath()) || Files.isSymbolicLink(target)) throw blocked("invalid-cleaning-target");
        String child = digest(staged);
        locked(() -> {
            if (!digest(real).equals(expectedVersion)) throw blocked("dataset-changed-before-cleaning");
            var registry = readRegistry();
            Family parentFamily = family(expectedVersion, inputRows);
            int[] parent = transformationLabels(registry, parentFamily.root(), parentFamily.rootRows());
            int[] inherited = new int[retained.length];
            var seen = new BitSet(inputRows);
            for (int index = 0; index < retained.length; index++) {
                int row = retained[index];
                if (row < 0 || row >= inputRows || seen.get(row)) throw blocked("invalid-cleaning-lineage");
                seen.set(row); inherited[index] = parentFamily.members()[row];
            }
            var modified = new BitSet(inputRows);
            for (int row : changed) {
                if (row < 0 || row >= inputRows || !seen.get(row)) throw blocked("invalid-modification-lineage");
                modified.set(row);
            }
            if (!Files.exists(directory.resolve(parentFamily.root() + ".json")))
                write(directory.resolve(parentFamily.root() + ".json"), new DiscoveryLedgerState(parentFamily.rootRows(), parent));
            registry.initialised().add(parentFamily.root());
            Path familyFile = directory.resolve("family-" + child + ".json");
            Family childFamily = new Family(parentFamily.root(), parentFamily.rootRows(), inherited);
            if (Files.exists(familyFile) && !sameFamily(mapper.readValue(familyFile.toFile(), Family.class), childFamily)
                    || !child.equals(expectedVersion) && registry.initialised().contains(child) && !Files.exists(familyFile)) {
                // Equal bytes reached from unrelated versions do not prove equal record identity.
                Files.writeString(directory.resolve("blocked-" + child), "ambiguous-version-lineage", StandardOpenOption.CREATE, StandardOpenOption.SYNC);
            } else if (!child.equals(parentFamily.root())) write(familyFile, childFamily);
            registry.initialised().add(child);
            String targetKey = pathKey(target);
            String previous = registry.paths().get(targetKey);
            // An unrelated, overwritten output has no provable row correspondence. Fail closed on subsequent disclosure.
            if (previous != null && !previous.equals(expectedVersion) && !previous.equals(child)
                    && registry.initialised().contains(previous)) {
                Files.writeString(directory.resolve("blocked-" + child), "unmapped-output-history", StandardOpenOption.CREATE, StandardOpenOption.SYNC);
            }
            Path parentBlock = directory.resolve("blocked-" + expectedVersion);
            if (Files.exists(parentBlock) && !complementOnlyBlock(parentBlock))
                Files.writeString(directory.resolve("blocked-" + child), "inherited-protected-history", StandardOpenOption.CREATE, StandardOpenOption.SYNC);
            write(registryFile, registry);
            if (previous != null) write(transition(targetKey, previous, child), Map.of("transaction", transaction, "parent", expectedVersion,
                    "output", child, "sourceRows", retained, "createdAt", java.time.Instant.now().toString()));
            else write(directory.resolve("lineage-" + targetKey + "-" + child + ".json"), Map.of("transaction", transaction,
                    "parent", expectedVersion, "output", child, "sourceRows", retained, "createdAt", java.time.Instant.now().toString()));
            install.run();
            if (!digest(target).equals(child)) throw blocked("cleaning-output-mismatch");
            return null;
        });
    }

    private Path transition(String pathKey, String parent, String child) {
        return directory.resolve("lineage-" + pathKey + "-" + parent + "-" + child + ".json");
    }

    public record Family(String root, int rootRows, int[] members) { }

    private Family family(String version, int rows) throws IOException {
        Path file = directory.resolve("family-" + version + ".json");
        if (!Files.exists(file)) return new Family(version, rows, java.util.stream.IntStream.range(0, rows).toArray());
        Family family = mapper.readValue(file.toFile(), Family.class);
        if (family.root() == null || !family.root().matches("[0-9a-f]{64}") || family.rootRows() < rows
                || family.members() == null || family.members().length != rows) throw blocked("invalid-version-family");
        BitSet seen = new BitSet(family.rootRows());
        for (int row : family.members()) {
            if (row < 0 || row >= family.rootRows() || seen.get(row)) throw blocked("invalid-version-membership");
            seen.set(row);
        }
        return family;
    }

    private boolean sameFamily(Family first, Family second) {
        return Objects.equals(first.root(), second.root()) && first.rootRows() == second.rootRows()
                && Arrays.equals(first.members(), second.members());
    }

    private BitSet expand(Family family, BitSet selected) {
        if (selected.length() > family.members().length) throw blocked("invalid-version-selection");
        BitSet expanded = new BitSet(family.rootRows());
        for (int row = selected.nextSetBit(0); row >= 0; row = selected.nextSetBit(row + 1)) expanded.set(family.members()[row]);
        return expanded;
    }

    private int[] project(int[] labels, int[] members) {
        return Arrays.stream(members).map(row -> labels[row]).toArray();
    }

    private int[] transformationLabels(DiscoveryLedgerRegistry registry, String version, int rows) throws IOException {
        Path stateFile = directory.resolve(version + ".json");
        if (!Files.exists(stateFile)) {
            if (registry.initialised().contains(version)) throw blocked("query-history-missing");
            return new int[rows];
        }
        DiscoveryLedgerState state = mapper.readValue(stateFile.toFile(), DiscoveryLedgerState.class);
        if (state.rows() != rows || state.labels() == null || state.labels().length != rows
                || Arrays.stream(state.labels()).anyMatch(label -> label < 0)) throw blocked("cleaning-history-mismatch");
        return state.labels();
    }

    private CohortPartition checkCohort(int[] labels, BitSet selected) {
        CohortPartition partition = new CohortPartition(labels);
        if (!partition.allow(List.of(selected))) throw blocked("query-overlaps-protected-history");
        return partition;
    }

    private DiscoveryDisclosureBlockedException blocked(String reason) {
        logger.info("Discovery release withheld: {}", reason);
        return new DiscoveryDisclosureBlockedException();
    }

    private DiscoveryLedgerRegistry readRegistry() throws IOException {
        DiscoveryLedgerRegistry value = mapper.readValue(registryFile.toFile(), DiscoveryLedgerRegistry.class);
        if (value.paths() == null || value.initialised() == null) throw new DiscoveryDisclosureBlockedException();
        return value;
    }
    private Path checkedPath(Path path) throws IOException {
        Path real = path.toRealPath();
        if (!real.startsWith(datasets.toRealPath()) || !Files.isRegularFile(real)) throw new DiscoveryDisclosureBlockedException();
        return real;
    }
    private static boolean supportedDataset(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".csv") || lower.endsWith(".xlsx");
    }
    private String pathKey(Path path) {
        return hash(path.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private String digest(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[65536]; int n;
            while ((n = input.read(buffer)) != -1) digest.update(buffer, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private String hash(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private void write(Path destination, Object value) throws IOException {
        Path temporary = Files.createTempFile(directory, "commit-", ".tmp");
        try {
            byte[] bytes = mapper.writeValueAsBytes(value);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            org.taniwha.util.DurableFiles.forceDirectory(directory);
        } finally { Files.deleteIfExists(temporary); }
    }
    private <T> T locked(LedgerOperation<T> action) throws IOException {
        synchronized (LOCKS.computeIfAbsent(directory, ignored -> new Object())) {
            try (FileChannel channel = FileChannel.open(directory.resolve("ledger.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var ignored = channel.lock()) { return action.run(); }
        }
    }
}
