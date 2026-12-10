package org.taniwha.service;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.taniwha.dto.DataCleaningOptionsDTO;
import org.taniwha.dto.CleaningValidationResponseDTO;
import org.taniwha.dto.NormalizationBoundsDTO;
import org.taniwha.dto.NormalizationColumnStatsDTO;
import org.taniwha.dto.NormalizationStatsResponseDTO;
import org.taniwha.privacy.DiscoveryDatasetVersion;
import org.taniwha.model.FileCategory;
import org.taniwha.util.DateUtil;
import org.taniwha.util.NumberUtil;
import org.taniwha.util.AggregateDisclosure;
import org.taniwha.privacy.CleaningDisclosureBlockedException;
import org.taniwha.service.jobs.CleaningProcessingJobs;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import jakarta.annotation.PreDestroy;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.Normalizer;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class DataCleaningService {

    private static final Logger logger = LoggerFactory.getLogger(DataCleaningService.class);
    private static final ReentrantLock[] FILE_LOCKS = java.util.stream.IntStream.range(0, 64)
            .mapToObj(index -> new ReentrantLock()).toArray(ReentrantLock[]::new);

    private final FileService fileService;
    private final DataProcessingService dataProcessingService;
    private final CleaningProcessingJobs cleaningJobs;
    private final ExecutorService cleaningExecutor;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.taniwha.privacy.DiscoveryQueryLedger disclosureHistory;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.taniwha.service.cleaning.CleaningTransactionFence cleaningFence;

    public DataCleaningService(FileService fileService,
                               DataProcessingService dataProcessingService,
                               CleaningProcessingJobs cleaningJobs) {
        this.fileService = fileService;
        this.dataProcessingService = dataProcessingService;
        this.cleaningJobs = cleaningJobs;
        AtomicInteger threads = new AtomicInteger();
        this.cleaningExecutor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(32), task -> {
                    Thread worker = new Thread(task, "data-cleaning-" + threads.incrementAndGet());
                    worker.setDaemon(true);
                    return worker;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    public void shutdown() {
        cleaningExecutor.shutdown();
        try {
            if (!cleaningExecutor.awaitTermination(5, TimeUnit.SECONDS)) cleaningExecutor.shutdownNow();
        } catch (InterruptedException interrupted) {
            cleaningExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public void startCleanJob(String jobId,
                              FileCategory category,
                              String name,
                              DataCleaningOptionsDTO opts) {
        try {
            cleaningExecutor.submit(() -> {
                try {
                    cleaningJobs.update(jobId, 10, name, "Preparing cleaning: " + name);
                    cleanInPlaceWithProgress(jobId, category, name, opts);
                    cleaningJobs.complete(jobId, "Cleaning completed successfully.");
                } catch (Exception e) {
                    logger.error("Cleaning job failed jobId={}", jobId, e);
                    cleaningJobs.fail(jobId, "Error cleaning file: " + (e.getMessage() == null ? "Unknown error" : e.getMessage()));
                }
            });
        } catch (RejectedExecutionException busy) {
            cleaningJobs.clear(jobId);
            throw busy;
        }
    }

    public void cleanInPlaceWithProgress(String jobId,
                                         FileCategory category,
                                         String name,
                                         DataCleaningOptionsDTO opts) {
        cleanFile(jobId, category, name, opts);
    }

    public void cleanInPlace(FileCategory category, String name, DataCleaningOptionsDTO opts) {
        cleanFile(null, category, name, opts);
    }

    private void cleanFile(String jobId, FileCategory category, String name, DataCleaningOptionsDTO opts) {
        try (var ignored = cleaningFence == null ? null : cleaningFence.publicAccess()) {
            cleanFileGuarded(jobId, category, name, opts);
        }
    }

    private void cleanFileGuarded(String jobId, FileCategory category, String name, DataCleaningOptionsDTO opts) {
        Objects.requireNonNull(category, "category is required");
        String fileName = Objects.toString(name, "").trim();
        if (fileName.isEmpty()) throw new IllegalArgumentException("name is required");

        Path file = fileService.resolveExistingFilePath(category, fileName);

        if (opts == null || !anyEnabled(opts)) {
            if (jobId != null) cleaningJobs.update(jobId, 100, fileName, "No cleaning options selected.");
            return;
        }

        String lower = file.getFileName().toString().toLowerCase(Locale.ROOT);
        requireSupportedFile(lower);
        Path output = lower.endsWith(".csv") ? file : file.resolveSibling(stripExt(fileName) + "_cleaned.csv");
        var lock = FILE_LOCKS[Math.floorMod(output.toAbsolutePath().normalize().hashCode(), FILE_LOCKS.length)];
        lock.lock();
        try {
            if (cleaningFence != null) cleaningFence.check();
            if (jobId != null) cleaningJobs.update(jobId, 20, fileName, "Reading file: " + fileName);
            Path staged = Files.createTempFile(output.toAbsolutePath().getParent(), ".cleaning-", ".csv");
            try {
                PreparedOutput prepared = prepareOutput(file, staged, opts, category == FileCategory.DATASETS);
                if (jobId != null) cleaningJobs.update(jobId, 85, fileName, "Writing cleaned file: " + fileName);
                if (cleaningFence != null) cleaningFence.check();
                if (prepared.outputVersion() != null) installPrepared(file, staged, output, prepared,
                        UUID.randomUUID().toString(), category == FileCategory.DATASETS);
            } finally { Files.deleteIfExists(staged); }
            if (jobId != null) cleaningJobs.update(jobId, 100, fileName, "Finished cleaning: " + fileName);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read file for cleaning", e);
        } finally {
            lock.unlock();
        }
    }

    public record PreparedOutput(int inputRows, int[] retainedRows, int[] changedRows, String sourceVersion, String outputVersion) {
        public PreparedOutput { retainedRows = retainedRows.clone(); changedRows = changedRows == null ? new int[0] : changedRows.clone(); }
        @Override public int[] retainedRows() { return retainedRows.clone(); }
        @Override public int[] changedRows() { return changedRows.clone(); }
    }

    public PreparedOutput prepareOutput(Path source, Path staged, DataCleaningOptionsDTO opts, boolean dataset) throws IOException {
        if (opts == null || !anyEnabled(opts)) throw new IllegalArgumentException("At least one cleaning option is required.");
        String version = org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(source);
        if (dataset && disclosureHistory != null) disclosureHistory.begin(source);
        List<Map<String,String>> rows = dataProcessingService.extractDataFromPath(source);
        var identities = new IdentityHashMap<Map<String,String>,Integer>();
        byte[][] before = new byte[rows.size()][];
        for (int index = 0; index < rows.size(); index++) {
            identities.put(rows.get(index), index); before[index] = rowFingerprint(rows.get(index));
        }
        List<Map<String,String>> cleaned = applyAllCleaningOperations(rows, opts);
        int[] retained = cleaned.stream().mapToInt(row -> {
            Integer identity = identities.get(row);
            if (identity == null) throw new IllegalStateException("Cleaning changed row identity; privacy lineage cannot be preserved.");
            return identity;
        }).toArray();
        var changed = new ArrayList<Integer>();
        for (Map<String,String> row : cleaned) {
            int identity = identities.get(row);
            if (!Arrays.equals(before[identity], rowFingerprint(row))) changed.add(identity);
        }
        int[] changedRows = changed.stream().mapToInt(Integer::intValue).toArray();
        if (!org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(source).equals(version))
            throw new IllegalArgumentException("The dataset changed while cleaning was being prepared. Retry the operation.");
        List<String> headers = rows.isEmpty() ? List.of() : new ArrayList<>(rows.get(0).keySet());
        if (cleaned.isEmpty() && ((!opts.isFilterRows() && !opts.isRemoveRowsWithMissingValues()) || headers.isEmpty()))
            return new PreparedOutput(rows.size(), retained, changedRows, version, null);
        writeCsvAtomically(staged, cleaned, opts, headers);
        return new PreparedOutput(rows.size(), retained, changedRows, version, org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(staged));
    }

    public void installPrepared(Path source, Path staged, Path output, PreparedOutput prepared, String transaction, boolean dataset) throws IOException {
        if (!org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(staged).equals(prepared.outputVersion()))
            throw new IllegalStateException("Prepared cleaning output changed; publication is blocked.");
        if (!org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(source).equals(prepared.sourceVersion()))
            throw new IllegalArgumentException("The dataset changed after cleaning was prepared.");
        if (dataset && disclosureHistory != null) {
            disclosureHistory.installCleanedVersion(source, prepared.sourceVersion(), prepared.inputRows(), prepared.retainedRows(), prepared.changedRows(),
                    output, staged, transaction, () -> installAtomically(staged, output));
        } else installAtomically(staged, output);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper ROW_JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private byte[] rowFingerprint(Map<String,String> row) throws IOException {
        try { return java.security.MessageDigest.getInstance("SHA-256").digest(ROW_JSON.writeValueAsBytes(new TreeMap<>(row))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public static void installAtomically(Path staged, Path output) throws IOException {
        Path temporary = Files.createTempFile(output.toAbsolutePath().getParent(), ".install-", ".tmp");
        try {
            Files.copy(staged, temporary, StandardCopyOption.REPLACE_EXISTING);
            try (var channel = java.nio.channels.FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            org.taniwha.util.DurableFiles.forceDirectory(output.toAbsolutePath().getParent());
        } finally { Files.deleteIfExists(temporary); }
    }

    public CleaningValidationResponseDTO validateCleaning(FileCategory category,
                                                           String name,
                                                           DataCleaningOptionsDTO opts) {
        Objects.requireNonNull(category, "category is required");
        String fileName = Objects.toString(name, "").trim();
        if (fileName.isEmpty()) throw new IllegalArgumentException("name is required");
        if (opts == null || !anyEnabled(opts)) {
            throw new IllegalArgumentException("At least one cleaning option is required.");
        }

        Path file = fileService.resolveExistingFilePath(category, fileName);
        String lowerFileName = file.getFileName().toString().toLowerCase(Locale.ROOT);
        requireSupportedFile(lowerFileName);

        final List<Map<String, String>> records;
        final String sourceVersion;
        try {
            sourceVersion = org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(file);
            if (category == FileCategory.DATASETS && disclosureHistory != null) disclosureHistory.begin(file);
            records = dataProcessingService.extractDataFromPath(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read file for cleaning validation", e);
        }

        int inputRows = records.size();
        List<Map<String, String>> cleaned = applyAllCleaningOperations(records, opts);
        resolveOutputDelimiter(opts);
        resolveOutputDecimalSeparator(opts);
        int outputColumns = cleaned.isEmpty() ? (records.isEmpty() ? 0 : records.get(0).size())
                : (int) cleaned.stream().flatMap(row -> row.keySet().stream()).distinct().count();
        try {
            if (!sourceVersion.equals(org.taniwha.privacy.DiscoveryDatasetVersion.fingerprint(file)))
                throw new IllegalArgumentException("Dataset changed during validation. Retry the complete selection.");
        } catch (IOException failure) { throw new UncheckedIOException("Could not verify dataset version", failure); }
        return new CleaningValidationResponseDTO(true, inputRows, cleaned.size(), outputColumns, opts.isFilterRows(), sourceVersion);
    }

    public NormalizationStatsResponseDTO getNormalizationStats(FileCategory category,
                                                                String name,
                                                                List<String> requestedColumns,
                                                                DataCleaningOptionsDTO cleaningOptions) {
        Objects.requireNonNull(category, "category is required");
        String fileName = Objects.toString(name, "").trim();
        if (fileName.isEmpty()) throw new IllegalArgumentException("name is required");

        Path file = fileService.resolveExistingFilePath(category, fileName);
        final List<Map<String, String>> records;
        final String version;
        try {
            version = DiscoveryDatasetVersion.fingerprint(file);
            records = dataProcessingService.extractDataFromPath(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read file for normalization statistics", e);
        }

        List<Map<String, String>> preparedRecords = cleaningOptions == null
                ? records
                : applyOperationsBeforeStatistics(records, cleaningOptions);

        Set<String> columns = extractColumnList(requestedColumns);
        boolean allNumeric = cleaningOptions != null
                && "all_numeric".equalsIgnoreCase(cleaningOptions.getNormalizationColumnMode());
        if (columns.isEmpty() && allNumeric) {
            columns = preparedRecords.stream()
                    .flatMap(row -> row.keySet().stream())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("At least one normalization column is required.");
        }

        Map<String, NormalizationColumnStatsDTO> stats = new LinkedHashMap<>();
        for (String column : columns) {
            boolean present = preparedRecords.stream().anyMatch(row -> row.containsKey(column));
            Double min = null;
            Double max = null;
            long validCount = 0;
            long invalidCount = 0;

            for (Map<String, String> row : preparedRecords) {
                String raw = row.get(column);
                if (isNullOrEmpty(raw)) continue;
                try {
                    double value = parseFiniteNumber(raw, column);
                    min = min == null ? value : Math.min(min, value);
                    max = max == null ? value : Math.max(max, value);
                    validCount++;
                } catch (IllegalArgumentException e) {
                    invalidCount++;
                }
            }

            stats.put(column, new NormalizationColumnStatsDTO(
                    present, min, max, validCount, invalidCount
            ));
        }
        try {
            if (!version.equals(DiscoveryDatasetVersion.fingerprint(file)))
                throw new IllegalArgumentException("Dataset changed during normalization preflight. Retry the complete selection.");
        } catch (IOException failure) { throw new UncheckedIOException("Could not verify normalization source", failure); }
        return new NormalizationStatsResponseDTO(stats, version);
    }

    private List<Map<String, String>> applyOperationsBeforeStatistics(List<Map<String, String>> records,
                                                                      DataCleaningOptionsDTO opts) {
        List<Map<String, String>> prepared = applyRowLevelOperations(records, opts);
        prepared = applyStringManipulation(prepared, opts);
        prepared = applyTextOperations(prepared, opts);
        prepared = applyDateAndNumericOperations(prepared, opts);
        prepared = applyEmailUrlPhoneOperations(prepared, opts);
        prepared = applyColumnAndTypeOperations(prepared, opts);
        validateRetainedRows(records.size(), prepared.size(), opts);
        return prepared;
    }

    private List<Map<String, String>> applyAllCleaningOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> cleaned = applyOperationsBeforeStatistics(records, opts);
        cleaned = applyStatisticalOperations(cleaned, opts);
        cleaned = applyFuzzyMatching(cleaned, opts);
        validateRetainedRows(records.size(), cleaned.size(), opts);
        
        return cleaned;
    }

    private void validateRetainedRows(int inputRows, int outputRows, DataCleaningOptionsDTO opts) {
        // Unlike an aggregate release, cleaning permits a small removed complement.
        if ((opts.isFilterRows() || outputRows < inputRows)
                && outputRows > 0 && outputRows < AggregateDisclosure.MIN_COUNT) {
            throw new CleaningDisclosureBlockedException();
        }
    }

    private List<Map<String, String>> applyRowLevelOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        if (opts.isRemoveColumns()) result = removeColumns(result, opts.getColumnsToRemove());
        if (opts.isFilterRows()) result = CleaningRowFilter.apply(result, opts.getRowFilter());
        
        if (opts.isRemoveEmptyRows()) result = removeEmptyRows(result);
        if (opts.isRemoveRowsWithMissingValues()) result = removeRowsWithMissingValues(result);
        if (opts.isRemoveDuplicates()) result = removeDuplicates(result);
        if (opts.isRemoveRowsWithPattern()) {
            result = removeRowsWithPattern(result, opts.getRowFilterColumn(), opts.getRowFilterPattern());
        }
        if (opts.isKeepOnlyNumericRows()) {
            result = keepOnlyNumericRows(result, extractColumnList(opts.getNumericValidationColumns()));
        }
        
        return result;
    }

    private List<Map<String, String>> applyTextOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        // Basic text operations
        if (opts.isTrimWhitespace()) result = trimWhitespace(result);
        if (opts.isRemoveExtraSpaces()) result = removeExtraSpaces(result);
        if (opts.isRemoveLineBreaks()) result = removeLineBreaks(result);
        if (opts.isNormalizeText()) result = normalizeText(result);
        
        // Case standardization
        if (opts.isStandardizeCase()) {
            String caseMode = Objects.toString(opts.getCaseMode(), "").trim();
            if (!caseMode.isEmpty()) {
                result = standardizeCase(result, caseMode);
            }
        }
        
        // Character cleaning
        if (opts.isRemoveSpecialCharacters()) result = removeSpecialCharacters(result);
        if (opts.isRemovePunctuation()) result = removePunctuation(result);
        if (opts.isRemoveNonPrintableChars()) result = removeNonPrintableChars(result);
        
        // Encoding operations
        if (opts.isFixEncoding()) result = fixEncoding(result);
        if (opts.isNormalizeUnicode()) {
            String norm = Objects.toString(opts.getUnicodeNormalization(), "NFC");
            result = normalizeUnicode(result, norm);
        }
        
        return result;
    }

    private List<Map<String, String>> applyDateAndNumericOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        // Date operations
        if (opts.isStandardizeDates()) {
            result = standardizeDates(result, opts.getDateOutputFormat());
        }
        if (opts.isExtractDateComponents()) {
            result = extractDateComponents(result);
        }

        // Numeric operations
        if (opts.isStandardizeNumeric()) {
            Set<String> numericCols = extractNumericColumns(opts);
            String mode = Objects.toString(opts.getNumericMode(), "").trim();
            if (!numericCols.isEmpty() && !mode.isEmpty()) {
                for (Map<String, String> row : result) {
                    standardizeNumericInPlace(row, numericCols, mode);
                }
            }
        }
        if (opts.isRemoveLeadingZeros()) result = removeLeadingZeros(result);
        if (opts.isRoundDecimals()) {
            int places = opts.getDecimalPlaces();
            result = roundDecimals(result, places);
        }
        
        return result;
    }

    private List<Map<String, String>> applyStringManipulation(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        if (opts.isReplaceValues() && opts.getReplacementMap() != null) {
            result = replaceValues(result, opts.getReplacementMap());
        }
        if (opts.isStripPrefix() && opts.getPrefixToStrip() != null) {
            result = stripPrefix(result, opts.getPrefixToStrip());
        }
        if (opts.isStripSuffix() && opts.getSuffixToStrip() != null) {
            result = stripSuffix(result, opts.getSuffixToStrip());
        }
        if (opts.isPadValues()) {
            result = padValues(result, opts.getPadDirection(), opts.getPadLength(), 
                              Objects.toString(opts.getPadCharacter(), " "));
        }

        // Missing value handling
        if (opts.isFillMissingValues()) {
            String strategy = Objects.toString(opts.getFillStrategy(), "").trim();
            List<String> fillCols = opts.getFillColumns();
            if (!strategy.isEmpty()) {
                result = fillMissingValues(result, strategy, opts.getFillConstantValue(), fillCols);
            }
        }
        
        return result;
    }

    private List<Map<String, String>> applyEmailUrlPhoneOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        // Email and URL operations
        if (opts.isExtractEmailDomain()) result = extractEmailDomain(result);
        if (opts.isValidateEmails()) result = validateEmails(result);
        if (opts.isExtractURLComponents()) result = extractURLComponents(result);
        if (opts.isNormalizeURLs()) result = normalizeURLs(result);

        // Phone number standardization
        if (opts.isStandardizePhoneNumbers()) {
            result = standardizePhoneNumbers(result, opts.getPhoneFormat(), opts.getDefaultCountryCode());
        }
        
        return result;
    }

    private List<Map<String, String>> applyColumnAndTypeOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        // Column operations
        if (opts.isSplitColumn() && opts.getColumnToSplit() != null) {
            result = splitColumn(result, opts.getColumnToSplit(), opts.getSplitDelimiter(), 
                                opts.getNewColumnNames());
        }
        if (opts.isMergeColumns() && opts.getColumnsToMerge() != null) {
            result = mergeColumns(result, opts.getColumnsToMerge(), opts.getMergeDelimiter(), 
                                 opts.getMergedColumnName());
        }

        // Data type conversion
        if (opts.isConvertDataTypes() && opts.getTypeConversionMap() != null) {
            result = convertDataTypes(result, opts.getTypeConversionMap());
        }
        
        return result;
    }

    private List<Map<String, String>> applyStatisticalOperations(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        if (opts.isNormalizeData()) {
            Set<String> normalizationColumns = "all_numeric".equalsIgnoreCase(opts.getNormalizationColumnMode())
                    ? findFullyNumericColumns(result)
                    : extractColumnList(opts.getNormalizeColumns());
            if (normalizationColumns.isEmpty()) {
                throw new IllegalArgumentException("No fully numeric columns were found to normalize.");
            }
            result = normalizeData(
                    result,
                    normalizationColumns,
                    opts.getNormalizationBounds(),
                    opts.getNormalizationScope(),
                    opts.getNormalizationInvalidValuePolicy()
            );
        }
        if (opts.isStandardizeData() && opts.getStandardizeColumns() != null) {
            result = standardizeDataZScore(result, extractColumnList(opts.getStandardizeColumns()));
        }
        if (opts.isBinData() && opts.getBinColumn() != null) {
            result = binData(result, opts.getBinColumn(), opts.getBinEdges(), opts.getBinLabels());
        }
        
        return result;
    }

    private Set<String> findFullyNumericColumns(List<Map<String, String>> records) {
        Set<String> candidates = records.stream()
                .flatMap(row -> row.keySet().stream())
                .collect(Collectors.toCollection(LinkedHashSet::new));

        return candidates.stream()
                .filter(column -> {
                    long populated = 0;
                    for (Map<String, String> row : records) {
                        String raw = row.get(column);
                        if (isNullOrEmpty(raw)) continue;
                        populated++;
                        try {
                            parseFiniteNumber(raw, column);
                        } catch (IllegalArgumentException e) {
                            return false;
                        }
                    }
                    return populated > 0;
                })
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private List<Map<String, String>> applyFuzzyMatching(List<Map<String, String>> records, DataCleaningOptionsDTO opts) {
        List<Map<String, String>> result = records;
        
        if (opts.isMergeSimilarValues() && opts.getFuzzyMatchColumns() != null) {
            result = mergeSimilarValues(result, 
                extractColumnList(opts.getFuzzyMatchColumns()),
                Objects.toString(opts.getMergeSimilarityAlgorithm(), "levenshtein"),
                opts.getMergeSimilarityThreshold() > 0 ? opts.getMergeSimilarityThreshold() : 0.85,
                opts.isMergeCaseInsensitive(),
                opts.isMergeTrimValues(),
                Objects.toString(opts.getMergePreferredValue(), "most_frequent")
            );
        }
        
        return result;
    }

    private boolean anyEnabled(DataCleaningOptionsDTO o) {
        return o.isRemoveDuplicates() || o.isRemoveEmptyRows() || o.isStandardizeDates() 
                || o.isStandardizeNumeric() || o.isTrimWhitespace() || o.isStandardizeCase()
                || o.isRemoveSpecialCharacters() || o.isFillMissingValues() || o.isNormalizeText()
                || o.isRemoveLeadingZeros() || o.isRemovePunctuation() || o.isRemoveExtraSpaces()
                || o.isRemoveLineBreaks() || o.isReplaceValues() || o.isStripPrefix()
                || o.isStripSuffix() || o.isPadValues() || o.isConvertDataTypes()
                || o.isExtractEmailDomain() || o.isValidateEmails() || o.isExtractURLComponents()
                || o.isNormalizeURLs() || o.isStandardizePhoneNumbers() || o.isFixEncoding()
                || o.isRemoveNonPrintableChars() || o.isNormalizeUnicode() || o.isSplitColumn()
                || o.isMergeColumns() || o.isRemoveRowsWithPattern() || o.isKeepOnlyNumericRows()
                || o.isNormalizeData() || o.isStandardizeData() || o.isBinData()
                || o.isExtractDateComponents() || o.isRoundDecimals() || o.isMergeSimilarValues()
                || o.isStandardizeCsvFormat() || o.isFilterRows() || o.isRemoveRowsWithMissingValues() || o.isRemoveColumns();
    }

    private Set<String> extractNumericColumns(DataCleaningOptionsDTO opts) {
        List<String> ids = opts.getNumericColumns();
        if (ids == null || ids.isEmpty()) return Collections.emptySet();

        return ids.stream()
                .filter(Objects::nonNull)
                .map(s -> {
                    int idx = s.lastIndexOf(":::");
                    return idx >= 0 ? s.substring(idx + 3) : s;
                })
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Set<String> extractColumnList(List<String> columns) {
        if (columns == null || columns.isEmpty()) return Collections.emptySet();
        return columns.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return (i >= 0) ? name.substring(0, i) : name;
    }

    private void requireSupportedFile(String name) {
        if (!name.endsWith(".csv") && !name.endsWith(".xlsx")) {
            throw new IllegalArgumentException("Cleaning supports CSV and XLSX files only.");
        }
    }

    private void writeCsvAtomically(Path target, List<Map<String, String>> rows, DataCleaningOptionsDTO opts, List<String> fallbackHeaders) {
        if (rows == null || (rows.isEmpty() && fallbackHeaders.isEmpty())) {
            logger.debug("Cleaning produced 0 rows; leaving file unchanged: {}", target);
            return;
        }

        List<String> headers = rows.isEmpty() ? fallbackHeaders : rows.stream().flatMap(row -> row.keySet().stream())
                .collect(Collectors.collectingAndThen(Collectors.toCollection(LinkedHashSet::new), ArrayList::new));

        char outputDelimiter = resolveOutputDelimiter(opts);
        char outputDecimalSeparator = resolveOutputDecimalSeparator(opts);
        CSVFormat fmt = CSVFormat.newFormat(outputDelimiter)
                .withHeader(headers.toArray(new String[0]))
                .withQuote('"')
                .withRecordSeparator(System.lineSeparator());

        Path dir = target.toAbsolutePath().getParent();
        final Path tmp;
        try {
            Files.createDirectories(dir);
            tmp = Files.createTempFile(dir, target.getFileName() + ".clean-", ".tmp");
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create output directory", e);
        }

        try (BufferedWriter w = Files.newBufferedWriter(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
             CSVPrinter p = new CSVPrinter(w, fmt)) {

            for (Map<String, String> row : rows) {
                List<String> rec = headers.stream()
                        .map(h -> formatOutputValue(row.get(h), outputDecimalSeparator))
                        .toList();
                p.printRecord(rec);
            }

        } catch (IOException e) {
            try { 
                Files.deleteIfExists(tmp); 
            } catch (IOException cleanupEx) {
                logger.debug("Failed to delete temp file during cleanup: {}", tmp, cleanupEx);
            }
            throw new UncheckedIOException("Failed to write cleaned CSV", e);
        }

        try {
            moveWithFallback(tmp, target);
        } catch (IOException e) {
            try { 
                Files.deleteIfExists(tmp); 
            } catch (IOException cleanupEx) {
                logger.debug("Failed to delete temp file during cleanup: {}", tmp, cleanupEx);
            }
            throw new UncheckedIOException("Failed to replace original file with cleaned version", e);
        }
    }

    private void moveWithFallback(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            logger.debug("Atomic move not supported, falling back: {}", e.getMessage());
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private char resolveOutputDelimiter(DataCleaningOptionsDTO opts) {
        if (opts == null || !opts.isStandardizeCsvFormat()) return ';';

        String raw = Objects.toString(opts.getCsvDelimiter(), "").trim();
        if (raw.isEmpty()) return ';';
        if ("\\t".equals(raw) || "TAB".equalsIgnoreCase(raw)) return '\t';
        if (raw.length() != 1) {
            throw new IllegalArgumentException("CSV delimiter must be a single character or TAB.");
        }
        return raw.charAt(0);
    }

    private char resolveOutputDecimalSeparator(DataCleaningOptionsDTO opts) {
        if (opts == null || !opts.isStandardizeCsvFormat()) return '.';

        String raw = Objects.toString(opts.getDecimalSeparator(), ".").trim();
        if (raw.length() != 1 || (raw.charAt(0) != '.' && raw.charAt(0) != ',')) {
            throw new IllegalArgumentException("Decimal separator must be '.' or ','.");
        }
        return raw.charAt(0);
    }

    private String formatOutputValue(String value, char outputDecimalSeparator) {
        String safeValue = Objects.toString(value, "");
        if (outputDecimalSeparator == '.') return normalizeDecimalSeparator(safeValue, '.');
        return normalizeDecimalSeparator(safeValue, ',');
    }

    private String normalizeDecimalSeparator(String rawValue, char outputDecimalSeparator) {
        if (rawValue == null || rawValue.isBlank()) return rawValue;

        String trimmed = rawValue.trim();
        int lastDot = trimmed.lastIndexOf('.');
        int lastComma = trimmed.lastIndexOf(',');
        int decimalIndex = Math.max(lastDot, lastComma);
        if (decimalIndex <= 0 || decimalIndex >= trimmed.length() - 1) return rawValue;

        String left = trimmed.substring(0, decimalIndex);
        String right = trimmed.substring(decimalIndex + 1);
        if (!right.chars().allMatch(Character::isDigit)) return rawValue;

        String sign = "";
        if (left.startsWith("+") || left.startsWith("-")) {
            sign = left.substring(0, 1);
            left = left.substring(1);
        }

        String normalizedLeft = left
                .replace(" ", "")
                .replace("_", "")
                .replace("'", "")
                .replace("’", "")
                .replace(".", "")
                .replace(",", "");

        if (normalizedLeft.isEmpty() || !normalizedLeft.chars().allMatch(Character::isDigit)) {
            return rawValue;
        }

        return sign + normalizedLeft + outputDecimalSeparator + right;
    }

    public List<Map<String, String>> removeDuplicates(List<Map<String, String>> records) {
        logger.debug("Removing duplicates from {} records", records.size());
        return records.stream().distinct().collect(Collectors.toList());
    }

    public List<Map<String, String>> removeEmptyRows(List<Map<String, String>> records) {
        logger.debug("Removing empty rows from {} records", records.size());
        return records.stream()
                .filter(r -> r.values().stream().anyMatch(v -> v != null && !v.trim().isEmpty()))
                .collect(Collectors.toList());
    }

    public List<Map<String, String>> removeRowsWithMissingValues(List<Map<String, String>> records) {
        Set<String> columns = records.stream().flatMap(row -> row.keySet().stream()).collect(Collectors.toSet());
        return records.stream()
                .filter(row -> !columns.isEmpty() && columns.stream().allMatch(column -> {
                    String value = row.get(column);
                    return value != null && !value.isBlank();
                }))
                .collect(Collectors.toList());
    }

    public List<Map<String, String>> removeColumns(List<Map<String, String>> records, List<String> names) {
        if (names == null || names.isEmpty() || names.size() > 100
                || names.stream().anyMatch(name -> name == null || name.isBlank() || name.length() > 500))
            throw new IllegalArgumentException("Specify 1 to 100 column names to remove, up to 500 characters each.");
        Set<String> removed = names.stream().map(String::strip).collect(Collectors.toSet());
        Set<String> remaining = records.stream().flatMap(row -> row.keySet().stream())
                .filter(column -> !removed.contains(column.strip())).collect(Collectors.toSet());
        if (!records.isEmpty() && remaining.isEmpty())
            throw new IllegalArgumentException("Cleaning must retain at least one column.");
        for (Map<String, String> row : records) row.keySet().removeIf(column -> removed.contains(column.strip()));
        return records;
    }

    public List<Map<String, String>> standardizeDates(List<Map<String, String>> records, String outputFormat) {
        String fmt = Optional.ofNullable(outputFormat).filter(s -> !s.isBlank()).orElse("yyyy-MM-dd");
        fmt = fmt.replace('Y', 'y').replace('D', 'd');

        DateTimeFormatter dtf = DateTimeFormatter.ofPattern(fmt);
        logger.debug("Standardizing dates to pattern {}", fmt);

        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> e : row.entrySet()) {
                String raw = e.getValue();
                if (raw != null && !raw.isEmpty())
                    DateUtil.parseDate(raw).ifPresent(parsed -> e.setValue(parsed.format(dtf)));
            }
        }
        return records;
    }

    public boolean isEmptyRow(Map<String, String> row) {
        return row.values().stream().allMatch(v -> v == null || v.trim().isEmpty());
    }

    public String dedupeKey(Map<String, String> row) {
        return row.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining("|"));
    }

    public void standardizeDatesInPlace(Map<String, String> row, String outputPattern) {
        String fmt = Optional.ofNullable(outputPattern)
                .filter(s -> !s.isBlank())
                .orElse("yyyy-MM-dd")
                .replace('Y', 'y').replace('D', 'd');
        DateTimeFormatter dtf = DateTimeFormatter.ofPattern(fmt);

        for (var e : row.entrySet()) {
            String raw = e.getValue();
            if (raw != null && !raw.isEmpty()) {
                DateUtil.parseDate(raw).ifPresent(ldt -> e.setValue(ldt.format(dtf)));
            }
        }
    }

    public void standardizeNumericInPlace(Map<String, String> row, Set<String> numericColumns, String mode) {
        for (String col : numericColumns) {
            if (!row.containsKey(col)) continue;
            String raw = row.get(col);
            if (raw == null || raw.isBlank()) continue;

            try {
                double d = NumberUtil.parseDouble(raw);
                switch (mode) {
                    case "double" -> row.put(col, Double.toString(d));
                    case "int_round" -> row.put(col, Long.toString(Math.round(d)));
                    case "int_trunc" -> row.put(col, Long.toString((long) d));
                    default -> logger.debug("Unknown numeric standardization mode: {}", mode);
                }
            } catch (Exception e) {
                logger.debug("Cannot parse numeric value for column {}: {}", col, raw);
            }
        }
    }

    public List<Map<String, String>> trimWhitespace(List<Map<String, String>> records) {
        logger.debug("Trimming whitespace from {} records", records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null) {
                    entry.setValue(value.trim());
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> removeExtraSpaces(List<Map<String, String>> records) {
        logger.debug("Removing extra spaces from {} records", records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    entry.setValue(value.replaceAll("\\s+", " ").trim());
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> removeLineBreaks(List<Map<String, String>> records) {
        logger.debug("Removing line breaks from {} records", records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    entry.setValue(value.replaceAll("[\\r\\n]+", " ").trim());
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> standardizeCase(List<Map<String, String>> records, String caseMode) {
        logger.debug("Standardizing case to {} for {} records", caseMode, records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    entry.setValue(switch (caseMode.toLowerCase()) {
                        case "upper" -> value.toUpperCase(Locale.ROOT);
                        case "lower" -> value.toLowerCase(Locale.ROOT);
                        case "title" -> toTitleCase(value);
                        case "sentence" -> toSentenceCase(value);
                        default -> value;
                    });
                }
            }
        }
        return records;
    }

    private String toTitleCase(String input) {
        if (input == null || input.isEmpty()) return input;
        String[] words = input.split("\\s+");
        StringBuilder result = new StringBuilder();
        for (String word : words) {
            if (!word.isEmpty()) {
                if (!result.isEmpty()) result.append(" ");
                result.append(Character.toTitleCase(word.charAt(0)));
                if (word.length() > 1) {
                    result.append(word.substring(1).toLowerCase(Locale.ROOT));
                }
            }
        }
        return result.toString();
    }

    private String toSentenceCase(String input) {
        if (input == null || input.isEmpty()) return input;
        String lower = input.toLowerCase(Locale.ROOT);
        return Character.toUpperCase(lower.charAt(0)) + (lower.length() > 1 ? lower.substring(1) : "");
    }

    public List<Map<String, String>> removeSpecialCharacters(List<Map<String, String>> records) {
        logger.debug("Removing special characters from {} records", records.size());
        String regex = "[^a-zA-Z0-9\\s.,\\-_]";

        return getMaps(records, regex);
    }

    public List<Map<String, String>> removePunctuation(List<Map<String, String>> records) {
        logger.debug("Removing punctuation from {} records", records.size());
        String regex = "\\p{Punct}";

        return getMaps(records, regex);
    }

    public List<Map<String, String>> removeNonPrintableChars(List<Map<String, String>> records) {
        logger.debug("Removing non-printable characters from {} records", records.size());
        String regex = "\\p{C}";

        return getMaps(records, regex);
    }

    @NotNull
    private List<Map<String, String>> getMaps(List<Map<String, String>> records, String regex) {
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    entry.setValue(value.replaceAll(regex, ""));
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> normalizeText(List<Map<String, String>> records) {
        logger.debug("Normalizing text for {} records", records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    String normalized = value.replaceAll("\\s+", " ").trim();
                    entry.setValue(normalized);
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> fixEncoding(List<Map<String, String>> records) {
        logger.debug("Fixing encoding issues for {} records", records.size());

        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value == null || value.isEmpty()) continue;
                if (!looksLikeMojibake(value)) continue;
                String candidate1252 = recode(value, Charset.forName("windows-1252"));
                String candidateLatin1 = recode(value, StandardCharsets.ISO_8859_1);
                String best = chooseBest(value, candidate1252, candidateLatin1);
                entry.setValue(best);
            }
        }

        return records;
    }

    private static String recode(String s, Charset assumedWrong) {
        return new String(s.getBytes(assumedWrong), StandardCharsets.UTF_8);
    }

    private static boolean looksLikeMojibake(String s) {
        return s.indexOf('Ã') >= 0
                || s.indexOf('Â') >= 0
                || s.contains("â€")
                || s.contains("â€™")
                || s.contains("ï¿½");
    }

    private static String chooseBest(String original, String... candidates) {
        String best = original;
        int bestScore = score(original);

        for (String c : candidates) {
            int s = score(c);
            if (s > bestScore && isSane(c)) {
                best = c;
                bestScore = s;
            }
        }
        return best;
    }

    private static int score(String s) {
        int score = 0;

        score -= 5 * countOf(s, 'Ã');
        score -= 5 * countOf(s, 'Â');
        score -= 5 * countSubstring(s, "â€");
        score -= 5 * countSubstring(s, "ï¿½");
        score += countLetters(s);
        return score;
    }

    private static boolean isSane(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t') {
                return false;
            }
        }
        return true;
    }

    private static int countOf(String s, char ch) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ch) n++;
        return n;
    }

    private static int countSubstring(String s, String sub) {
        int n = 0;
        int idx = 0;
        while ((idx = s.indexOf(sub, idx)) >= 0) {
            n++;
            idx += sub.length();
        }
        return n;
    }

    private static int countLetters(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) n++;
        }
        return n;
    }

    public List<Map<String, String>> normalizeUnicode(List<Map<String, String>> records, String normalizationForm) {
        logger.debug("Normalizing Unicode to {} for {} records", normalizationForm, records.size());
        Normalizer.Form form = switch (normalizationForm.toUpperCase()) {
            case "NFD" -> Normalizer.Form.NFD;
            case "NFKC" -> Normalizer.Form.NFKC;
            case "NFKD" -> Normalizer.Form.NFKD;
            default -> Normalizer.Form.NFC;
        };
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    entry.setValue(Normalizer.normalize(value, form));
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> removeLeadingZeros(List<Map<String, String>> records) {
        logger.debug("Removing leading zeros from {} records", records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && value.matches("^0+\\d+.*")) {
                    entry.setValue(value.replaceFirst("^0+", ""));
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> roundDecimals(List<Map<String, String>> records, int decimalPlaces) {
        logger.debug("Rounding decimals to {} places for {} records", decimalPlaces, records.size());
        double factor = Math.pow(10, decimalPlaces);
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    try {
                        double num = NumberUtil.parseDouble(value);
                        double rounded = Math.round(num * factor) / factor;
                        entry.setValue(String.valueOf(rounded));
                    } catch (Exception e) {
                        logger.debug("Cannot round non-numeric value: {}", e.getMessage());
                        // Not a number, leave as is
                    }
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> replaceValues(List<Map<String, String>> records, Map<String, String> replacementMap) {
        logger.debug("Replacing values for {} records", records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && replacementMap.containsKey(value)) {
                    entry.setValue(replacementMap.get(value));
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> stripPrefix(List<Map<String, String>> records, String prefix) {
        logger.debug("Stripping prefix '{}' from {} records", prefix, records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && value.startsWith(prefix)) {
                    entry.setValue(value.substring(prefix.length()));
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> stripSuffix(List<Map<String, String>> records, String suffix) {
        logger.debug("Stripping suffix '{}' from {} records", suffix, records.size());
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && value.endsWith(suffix)) {
                    entry.setValue(value.substring(0, value.length() - suffix.length()));
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> padValues(List<Map<String, String>> records, String direction, 
                                                int length, String padChar) {
        logger.debug("Padding values to length {} ({}) for {} records", length, direction, records.size());
        String pad = padChar.isEmpty() ? " " : String.valueOf(padChar.charAt(0));
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && value.length() < length) {
                    int needed = length - value.length();
                    String padding = pad.repeat(needed);
                    entry.setValue("left".equalsIgnoreCase(direction) ? padding + value : value + padding);
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> extractDateComponents(List<Map<String, String>> records) {
        logger.debug("Extracting date components for {} records", records.size());
        
        for (Map<String, String> row : records) {
            Map<String, String> newColumns = new HashMap<>();
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    DateUtil.parseDate(value).ifPresent(ldt -> {
                        String colName = entry.getKey();
                        newColumns.put(colName + "_year", String.valueOf(ldt.getYear()));
                        newColumns.put(colName + "_month", String.valueOf(ldt.getMonthValue()));
                        newColumns.put(colName + "_day", String.valueOf(ldt.getDayOfMonth()));
                    });
                }
            }
            row.putAll(newColumns);
        }
        return records;
    }

    public List<Map<String, String>> fillMissingValues(List<Map<String, String>> records, String strategy, 
                                                        String constantValue, List<String> targetColumns) {
        if (records.isEmpty()) return records;
        
        logger.debug("Filling missing values with strategy '{}' for {} records", strategy, records.size());
        Set<String> columns = targetColumns != null && !targetColumns.isEmpty() 
                ? extractColumnList(targetColumns)
                : new LinkedHashSet<>(records.get(0).keySet());
        
        for (String column : columns) {
            switch (strategy.toLowerCase()) {
                case "constant" -> fillWithConstant(records, column, constantValue != null ? constantValue : "");
                case "mean" -> fillWithMean(records, column);
                case "median" -> fillWithMedian(records, column);
                case "mode" -> fillWithMode(records, column);
                case "forward" -> fillForward(records, column);
                case "backward" -> fillBackward(records, column);
                case "interpolate" -> fillInterpolate(records, column);
                default -> logger.debug("Unknown fill strategy: {}", strategy);
            }
        }
        
        return records;
    }

    private void fillWithConstant(List<Map<String, String>> records, String column, String value) {
        for (Map<String, String> row : records) {
            if (isNullOrEmpty(row.get(column))) {
                row.put(column, value);
            }
        }
    }

    private void fillWithMean(List<Map<String, String>> records, String column) {
        List<Double> values = new ArrayList<>();
        for (Map<String, String> row : records) {
            String val = row.get(column);
            if (!isNullOrEmpty(val)) {
                try {
                    values.add(NumberUtil.parseDouble(val));
                } catch (Exception e) {
                    logger.debug("Non-numeric value found in column {}, skipping mean fill: {}", column, e.getMessage());
                    return;
                }
            }
        }
        
        if (values.isEmpty()) return;
        double mean = values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        String meanStr = String.valueOf(mean);
        
        for (Map<String, String> row : records) {
            if (isNullOrEmpty(row.get(column))) {
                row.put(column, meanStr);
            }
        }
    }

    private void fillWithMedian(List<Map<String, String>> records, String column) {
        List<Double> values = new ArrayList<>();
        for (Map<String, String> row : records) {
            String val = row.get(column);
            if (!isNullOrEmpty(val)) {
                try {
                    values.add(NumberUtil.parseDouble(val));
                } catch (Exception e) {
                    logger.debug("Non-numeric value found in column {}, skipping median fill: {}", column, e.getMessage());
                    return;
                }
            }
        }
        
        if (values.isEmpty()) return;
        Collections.sort(values);
        double median = values.size() % 2 == 0
                ? (values.get(values.size() / 2 - 1) + values.get(values.size() / 2)) / 2.0
                : values.get(values.size() / 2);
        String medianStr = String.valueOf(median);
        
        for (Map<String, String> row : records) {
            if (isNullOrEmpty(row.get(column))) {
                row.put(column, medianStr);
            }
        }
    }

    private void fillWithMode(List<Map<String, String>> records, String column) {
        Map<String, Integer> frequency = new HashMap<>();
        for (Map<String, String> row : records) {
            String val = row.get(column);
            if (!isNullOrEmpty(val)) {
                frequency.put(val, frequency.getOrDefault(val, 0) + 1);
            }
        }
        
        if (frequency.isEmpty()) return;
        String mode = frequency.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse("");
        
        for (Map<String, String> row : records) {
            if (isNullOrEmpty(row.get(column))) {
                row.put(column, mode);
            }
        }
    }

    private void fillForward(List<Map<String, String>> records, String column) {
        String lastValue = null;
        for (Map<String, String> row : records) {
            String val = row.get(column);
            if (isNullOrEmpty(val)) {
                if (lastValue != null) {
                    row.put(column, lastValue);
                }
            } else {
                lastValue = val;
            }
        }
    }

    private void fillBackward(List<Map<String, String>> records, String column) {
        String nextValue = null;
        for (int i = records.size() - 1; i >= 0; i--) {
            Map<String, String> row = records.get(i);
            String val = row.get(column);
            if (isNullOrEmpty(val)) {
                if (nextValue != null) {
                    row.put(column, nextValue);
                }
            } else {
                nextValue = val;
            }
        }
    }

    private void fillInterpolate(List<Map<String, String>> records, String column) {
        // Linear interpolation for numeric values
        for (int i = 0; i < records.size(); i++) {
            if (isNullOrEmpty(records.get(i).get(column))) {
                // Find previous and next non-null values
                Double prev = null;
                Double next = null;
                int prevIdx = -1;
                int nextIdx = -1;
                
                for (int j = i - 1; j >= 0; j--) {
                    try {
                        prev = NumberUtil.parseDouble(records.get(j).get(column));
                        prevIdx = j;
                        break;
                    } catch (Exception e) {
                        logger.debug("Skipping non-numeric value for interpolation at row {}: {}", j, e.getMessage());
                    }
                }
                
                for (int j = i + 1; j < records.size(); j++) {
                    try {
                        next = NumberUtil.parseDouble(records.get(j).get(column));
                        nextIdx = j;
                        break;
                    } catch (Exception e) {
                        logger.debug("Skipping non-numeric value for interpolation at row {}: {}", j, e.getMessage());
                    }
                }
                
                if (prev != null && next != null) {
                    double interpolated = prev + (next - prev) * (i - prevIdx) / (nextIdx - prevIdx);
                    records.get(i).put(column, String.valueOf(interpolated));
                }
            }
        }
    }

    public List<Map<String, String>> extractEmailDomain(List<Map<String, String>> records) {
        logger.debug("Extracting email domains for {} records", records.size());
        Pattern emailPattern = Pattern.compile("([a-zA-Z0-9._%+-]+)@([a-zA-Z0-9.-]+\\.[a-zA-Z]{2,})");
        
        for (Map<String, String> row : records) {
            Map<String, String> newColumns = new HashMap<>();
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null) {
                    Matcher matcher = emailPattern.matcher(value);
                    if (matcher.find()) {
                        newColumns.put(entry.getKey() + "_domain", matcher.group(2));
                    }
                }
            }
            row.putAll(newColumns);
        }
        return records;
    }

    public List<Map<String, String>> validateEmails(List<Map<String, String>> records) {
        logger.debug("Validating emails for {} records", records.size());
        Pattern emailPattern = Pattern.compile("^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}$");
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty() && !emailPattern.matcher(value).matches() && value.contains("@")) {
                        // Mark invalid emails
                        entry.setValue("");
                    }
            }
        }
        return records;
    }

    public List<Map<String, String>> extractURLComponents(List<Map<String, String>> records) {
        logger.debug("Extracting URL components for {} records", records.size());
        Pattern urlPattern = Pattern.compile("(https?://)([^/]+)(/[^?]*)?(\\?.*)?");
        
        for (Map<String, String> row : records) {
            Map<String, String> newColumns = new HashMap<>();
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && value.startsWith("http")) {
                    Matcher matcher = urlPattern.matcher(value);
                    if (matcher.matches()) {
                        String colName = entry.getKey();
                        newColumns.put(colName + "_protocol", matcher.group(1));
                        newColumns.put(colName + "_domain", matcher.group(2));
                        if (matcher.group(3) != null) newColumns.put(colName + "_path", matcher.group(3));
                        if (matcher.group(4) != null) newColumns.put(colName + "_query", matcher.group(4));
                    }
                }
            }
            row.putAll(newColumns);
        }
        return records;
    }

    public List<Map<String, String>> normalizeURLs(List<Map<String, String>> records) {
        logger.debug("Normalizing URLs for {} records", records.size());
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && (value.startsWith("http://") || value.startsWith("https://"))) {
                    value = value.toLowerCase(Locale.ROOT);
                    if (value.endsWith("/")) {
                        value = value.substring(0, value.length() - 1);
                    }
                    entry.setValue(value);
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> standardizePhoneNumbers(List<Map<String, String>> records, 
                                                              String format, String countryCode) {
        logger.debug("Standardizing phone numbers to {} format for {} records", format, records.size());
        String code = countryCode != null ? countryCode : "+1";
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> entry : row.entrySet()) {
                String value = entry.getValue();
                if (value != null && !value.isEmpty()) {
                    // Remove all non-digit characters
                    String digits = value.replaceAll("\\D", "");
                    if (digits.length() >= 10) {
                        String formatted = switch (format != null ? format.toLowerCase() : "national") {
                            case "international" -> code + " " + formatPhoneDigits(digits);
                            case "e164" -> code + digits.substring(digits.length() - 10);
                            default -> formatPhoneDigits(digits); // national
                        };
                        entry.setValue(formatted);
                    }
                }
            }
        }
        return records;
    }

    private String formatPhoneDigits(String digits) {
        if (digits.length() >= 10) {
            String last10 = digits.substring(digits.length() - 10);
            return "(" + last10.substring(0, 3) + ") " + last10.substring(3, 6) + "-" + last10.substring(6);
        }
        return digits;
    }

    public List<Map<String, String>> splitColumn(List<Map<String, String>> records, String columnName, 
                                                  String delimiter, List<String> newNames) {
        logger.debug("Splitting column '{}' for {} records", columnName, records.size());
        String delim = delimiter != null ? delimiter : ",";
        
        for (Map<String, String> row : records) {
            String value = row.get(columnName);
            if (value != null) {
                String[] parts = value.split(Pattern.quote(delim), -1);
                for (int i = 0; i < parts.length; i++) {
                    String newName = (newNames != null && i < newNames.size()) 
                            ? newNames.get(i) 
                            : columnName + "_part" + (i + 1);
                    row.put(newName, parts[i].trim());
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> mergeColumns(List<Map<String, String>> records, List<String> columns, 
                                                   String delimiter, String newColumnName) {
        logger.debug("Merging columns {} for {} records", columns, records.size());
        String delim = delimiter != null ? delimiter : " ";
        String newName = newColumnName != null ? newColumnName : "merged_column";
        
        for (Map<String, String> row : records) {
            StringBuilder merged = new StringBuilder();
            for (String col : columns) {
                String val = row.get(col);
                if (val != null && !val.isEmpty()) {
                    if (!merged.isEmpty()) merged.append(delim);
                    merged.append(val);
                }
            }
            row.put(newName, merged.toString());
        }
        return records;
    }

    public List<Map<String, String>> convertDataTypes(List<Map<String, String>> records, 
                                                       Map<String, String> typeMap) {
        logger.debug("Converting data types for {} records", records.size());
        
        for (Map<String, String> row : records) {
            for (Map.Entry<String, String> typeEntry : typeMap.entrySet()) {
                String column = typeEntry.getKey();
                String targetType = typeEntry.getValue();
                String value = row.get(column);
                
                if (value != null && !value.isEmpty()) {
                    try {
                        String converted = switch (targetType.toLowerCase()) {
                            case "integer" -> String.valueOf((long) NumberUtil.parseDouble(value));
                            case "float" -> String.valueOf(NumberUtil.parseDouble(value));
                            case "boolean" -> String.valueOf(Boolean.parseBoolean(value));
                            case "string" -> value;
                            default -> value;
                        };
                        row.put(column, converted);
                    } catch (Exception e) {
                        logger.debug("Failed to convert {} to {}: {}", column, targetType, value);
                    }
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> removeRowsWithPattern(List<Map<String, String>> records, 
                                                            String column, String patternStr) {
        if (column == null || patternStr == null) return records;
        logger.debug("Removing rows with pattern '{}' in column '{}' from {} records", 
                    patternStr, column, records.size());
        Pattern pattern = Pattern.compile(patternStr);
        
        return records.stream()
                .filter(row -> {
                    String value = row.get(column);
                    return value == null || !pattern.matcher(value).find();
                })
                .collect(Collectors.toList());
    }

    public List<Map<String, String>> keepOnlyNumericRows(List<Map<String, String>> records, 
                                                          Set<String> columns) {
        if (columns.isEmpty()) return records;
        
        logger.debug("Keeping only numeric rows for columns {} from {} records", columns, records.size());
        
        return records.stream()
                .filter(row -> {
                    for (String col : columns) {
                        String value = row.get(col);
                        if (value == null || value.isEmpty()) return false;
                        try {
                            NumberUtil.parseDouble(value);
                        } catch (Exception e) {
                            return false;
                        }
                    }
                    return true;
                })
                .collect(Collectors.toList());
    }


    public List<Map<String, String>> normalizeData(List<Map<String, String>> records, Set<String> columns) {
        return normalizeData(records, columns, Collections.emptyMap(), "per_file", "fail");
    }

    public List<Map<String, String>> normalizeData(List<Map<String, String>> records,
                                                   Set<String> columns,
                                                   Map<String, NormalizationBoundsDTO> sharedBounds,
                                                   String scope,
                                                   String invalidValuePolicy) {
        logger.debug("Normalizing data for columns {} in {} records", columns, records.size());

        String resolvedScope = Objects.toString(scope, "per_file").trim().toLowerCase(Locale.ROOT);
        String resolvedInvalidPolicy = Objects.toString(invalidValuePolicy, "fail").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("per_file", "selection").contains(resolvedScope)) {
            throw new IllegalArgumentException("Normalization scope must be 'selection' or 'per_file'.");
        }
        if (!Set.of("fail", "keep").contains(resolvedInvalidPolicy)) {
            throw new IllegalArgumentException("Normalization invalid-value policy must be 'fail' or 'keep'.");
        }

        Map<String, NormalizationBoundsDTO> bounds = sharedBounds == null
                ? Collections.emptyMap()
                : sharedBounds;

        for (String column : columns) {
            List<Double> values = new ArrayList<>();
            long invalidCount = 0;
            boolean present = records.stream().anyMatch(row -> row.containsKey(column));
            if (!present && !records.isEmpty()) {
                throw new IllegalArgumentException("Normalization column not found: " + column);
            }

            for (Map<String, String> row : records) {
                String val = row.get(column);
                if (!isNullOrEmpty(val)) {
                    try {
                        values.add(parseFiniteNumber(val, column));
                    } catch (IllegalArgumentException e) {
                        invalidCount++;
                    }
                }
            }

            if (invalidCount > 0 && "fail".equals(resolvedInvalidPolicy)) {
                throw new IllegalArgumentException(
                        "Column '" + column + "' contains " + invalidCount + " non-numeric value(s). " +
                        "Clean or convert them before normalization, or choose to keep invalid values."
                );
            }
            if (values.isEmpty()) {
                throw new IllegalArgumentException("Column '" + column + "' contains no numeric values to normalize.");
            }

            NormalizationBoundsDTO configuredBounds = bounds.get(column);
            if ("selection".equals(resolvedScope) && configuredBounds == null) {
                throw new IllegalArgumentException("Shared normalization bounds are missing for column: " + column);
            }

            double min = configuredBounds == null
                    ? values.stream().mapToDouble(Double::doubleValue).min().orElseThrow()
                    : configuredBounds.getMin();
            double max = configuredBounds == null
                    ? values.stream().mapToDouble(Double::doubleValue).max().orElseThrow()
                    : configuredBounds.getMax();
            if (!Double.isFinite(min) || !Double.isFinite(max) || max < min) {
                throw new IllegalArgumentException("Invalid normalization bounds for column: " + column);
            }
            double range = max - min;

            for (Map<String, String> row : records) {
                String val = row.get(column);
                if (!isNullOrEmpty(val)) {
                    try {
                        double num = parseFiniteNumber(val, column);
                        double normalized = range == 0 ? 0.0 : (num - min) / range;
                        row.put(column, String.valueOf(normalized));
                    } catch (IllegalArgumentException e) {
                        if (!"keep".equals(resolvedInvalidPolicy)) throw e;
                    }
                }
            }
        }
        return records;
    }

    private double parseFiniteNumber(String raw, String column) {
        try {
            double value = NumberUtil.parseDouble(raw);
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("Non-finite numeric value in column: " + column);
            }
            return value;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid numeric value '" + raw + "' in column: " + column, e);
        }
    }

    public List<Map<String, String>> standardizeDataZScore(List<Map<String, String>> records, Set<String> columns) {
        logger.debug("Standardizing data (Z-score) for columns {} in {} records", columns, records.size());
        
        for (String column : columns) {
            List<Double> values = new ArrayList<>();
            for (Map<String, String> row : records) {
                String val = row.get(column);
                if (!isNullOrEmpty(val)) {
                    try {
                        values.add(NumberUtil.parseDouble(val));
                    } catch (Exception e) {
                        logger.debug("Skipping non-numeric value in column {} for z-score standardization: {}", column, e.getMessage());
                    }
                }
            }
            
            if (values.isEmpty()) continue;
            
            double mean = values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double variance = values.stream()
                    .mapToDouble(v -> Math.pow(v - mean, 2))
                    .average()
                    .orElse(0.0);
            double stdDev = Math.sqrt(variance);
            
            if (stdDev == 0) continue;
            
            for (Map<String, String> row : records) {
                String val = row.get(column);
                if (!isNullOrEmpty(val)) {
                    try {
                        double num = NumberUtil.parseDouble(val);
                        double standardized = (num - mean) / stdDev;
                        row.put(column, String.valueOf(standardized));
                    } catch (Exception e) {
                        logger.debug("Cannot standardize value in column {}: {}", column, e.getMessage());
                    }
                }
            }
        }
        return records;
    }

    public List<Map<String, String>> binData(List<Map<String, String>> records, String column, 
                                              List<Double> edges, List<String> labels) {
        if (edges == null || edges.isEmpty()) return records;
        
        logger.debug("Binning column '{}' for {} records", column, records.size());
        String newColumnName = column + "_binned";
        
        for (Map<String, String> row : records) {
            String val = row.get(column);
            if (!isNullOrEmpty(val)) {
                try {
                    double num = NumberUtil.parseDouble(val);
                    String bin = "unknown";
                    
                    for (int i = 0; i < edges.size() - 1; i++) {
                        if (num >= edges.get(i) && num < edges.get(i + 1)) {
                            bin = (labels != null && i < labels.size()) ? labels.get(i) : "bin_" + i;
                            break;
                        }
                    }
                    // Handle last edge
                    if (num >= edges.get(edges.size() - 1)) {
                        int lastIdx = edges.size() - 1;
                        bin = (labels != null && lastIdx < labels.size()) ? labels.get(lastIdx) : "bin_" + lastIdx;
                    }
                    
                    row.put(newColumnName, bin);
                } catch (Exception e) {
                    logger.debug("Cannot bin value in column {}: {}", column, e.getMessage());
                }
            }
        }
        return records;
    }

    List<Map<String, String>> mergeSimilarValues(List<Map<String, String>> records, 
                                                         Set<String> columns,
                                                         String algorithm,
                                                         double threshold,
                                                         boolean caseInsensitive,
                                                         boolean trimValues,
                                                         String preferredValue) {
        if (records.isEmpty() || columns.isEmpty()) return records;
        
        logger.debug("Merging similar values in {} columns using {} algorithm (threshold: {})", 
                    columns.size(), algorithm, threshold);
        
        for (String column : columns) {
            // Collect all unique ORIGINAL values and their normalized forms
            Map<String, String> valueToNormalized = new HashMap<>(); // original -> normalized
            Map<String, Integer> valueCounts = new HashMap<>(); // normalized -> count
            List<String> originalValues = new ArrayList<>();
            
            for (Map<String, String> row : records) {
                String val = row.get(column);
                if (isNullOrEmpty(val)) continue;
                
                String normalized = trimValues ? val.trim() : val;
                normalized = caseInsensitive ? normalized.toLowerCase() : normalized;
                
                if (!valueToNormalized.containsKey(val)) {
                    valueToNormalized.put(val, normalized);
                    originalValues.add(val);
                }
                valueCounts.merge(normalized, 1, Integer::sum);
            }
            
            if (originalValues.size() < 2) continue; // Nothing to merge
            
            // Build similarity groups - values that should be merged together
            Map<String, String> valueMapping = new HashMap<>(); // original -> canonical
            Set<String> processedOriginals = new HashSet<>();
            
            for (int i = 0; i < originalValues.size(); i++) {
                String origValue1 = originalValues.get(i);
                if (processedOriginals.contains(origValue1)) continue;
                
                String norm1 = valueToNormalized.get(origValue1);
                
                // Find all similar values
                List<String> similarGroup = new ArrayList<>();
                similarGroup.add(origValue1);
                
                for (int j = i + 1; j < originalValues.size(); j++) {
                    String origValue2 = originalValues.get(j);
                    if (processedOriginals.contains(origValue2)) continue;
                    
                    String norm2 = valueToNormalized.get(origValue2);
                    
                    double similarity = calculateSimilarity(norm1, norm2, algorithm);
                    
                    if (similarity >= threshold) {
                        similarGroup.add(origValue2);
                    }
                }
                
                // Choose canonical value from the group (using normalized counts)
                if (similarGroup.size() > 1) {
                    // Build counts map for original values in this group
                    Map<String, Integer> groupCounts = new HashMap<>();
                    for (String orig : similarGroup) {
                        String norm = valueToNormalized.get(orig);
                        groupCounts.put(orig, valueCounts.getOrDefault(norm, 0));
                    }
                    
                    String canonical = chooseCanonicalValue(similarGroup, groupCounts, preferredValue);
                    
                    for (String variant : similarGroup) {
                        valueMapping.put(variant, canonical);
                        processedOriginals.add(variant); // Mark as processed
                    }
                    
                    logger.debug("Merged {} similar values in column '{}' to canonical value: '{}'", 
                                similarGroup.size(), column, canonical);
                } else {
                    processedOriginals.add(origValue1);
                }
            }
            
            // Apply mappings to all rows
            if (!valueMapping.isEmpty()) {
                for (Map<String, String> row : records) {
                    String val = row.get(column);
                    if (isNullOrEmpty(val)) continue;
                    
                    String canonical = valueMapping.get(val);
                    if (canonical != null) {
                        row.put(column, canonical);
                    }
                }
            }
        }
        
        return records;
    }

    private double calculateSimilarity(String s1, String s2, String algorithm) {
        if (s1 == null || s2 == null) return 0.0;
        if (s1.equals(s2)) return 1.0;
        
        switch (algorithm.toLowerCase()) {
            case "jaro_winkler":
                JaroWinklerSimilarity jaro = new JaroWinklerSimilarity();
                return jaro.apply(s1, s2);
                
            case "cosine":
                return cosineSimilarity(s1, s2);
                
            case "levenshtein":
            default:
                // Levenshtein distance normalized to 0-1 similarity
                LevenshteinDistance lev = new LevenshteinDistance();
                int distance = lev.apply(s1, s2);
                int maxLen = Math.max(s1.length(), s2.length());
                if (maxLen == 0) return 1.0;
                return 1.0 - ((double) distance / maxLen);
        }
    }

    private double cosineSimilarity(String s1, String s2) {
        Set<String> trigrams1 = getTrigrams(s1);
        Set<String> trigrams2 = getTrigrams(s2);
        
        if (trigrams1.isEmpty() && trigrams2.isEmpty()) return 1.0;
        if (trigrams1.isEmpty() || trigrams2.isEmpty()) return 0.0;
        
        Set<String> intersection = new HashSet<>(trigrams1);
        intersection.retainAll(trigrams2);
        
        double dotProduct = intersection.size();
        double magnitude1 = Math.sqrt(trigrams1.size());
        double magnitude2 = Math.sqrt(trigrams2.size());
        
        return dotProduct / (magnitude1 * magnitude2);
    }

    private Set<String> getTrigrams(String s) {
        Set<String> trigrams = new HashSet<>();
        if (s.length() < 3) {
            trigrams.add(s);
            return trigrams;
        }
        
        for (int i = 0; i <= s.length() - 3; i++) {
            trigrams.add(s.substring(i, i + 3));
        }
        return trigrams;
    }

    private String chooseCanonicalValue(List<String> group, Map<String, Integer> counts, String strategy) {
        if (group.isEmpty()) return "";
        if (group.size() == 1) return group.get(0);

        return switch (strategy.toLowerCase()) {
            case "most_frequent" -> group.stream()
                    .max(Comparator.comparingInt(v -> counts.getOrDefault(v, 0)))
                    .orElse(group.get(0));
            case "shortest" -> group.stream()
                    .min(Comparator.comparingInt(String::length))
                    .orElse(group.get(0));
            case "longest" -> group.stream()
                    .max(Comparator.comparingInt(String::length))
                    .orElse(group.get(0));
            case "alphabetical" -> group.stream()
                    .min(String::compareTo)
                    .orElse(group.get(0));
            default -> group.get(0);
        };
    }
    private boolean isNullOrEmpty(String value) {
        return value == null || value.trim().isEmpty();
    }
}
