package org.taniwha.service.cleaning;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.taniwha.dto.*;
import org.taniwha.model.FileCategory;
import org.taniwha.privacy.*;
import org.taniwha.security.FileFilter;
import org.taniwha.service.*;
import org.taniwha.service.jobs.CleaningProcessingJobs;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CleaningTransactionStoreTest {
    @TempDir Path base;
    private FileService files;
    private DataCleaningService cleaning;
    private CleaningTransactionFence fence;
    private CleaningTransactionStore store;
    private DiscoveryQueryLedger history;

    @BeforeEach void setup() throws Exception {
        Files.createDirectories(base.resolve("datasets"));
        files = mock(FileService.class);
        when(files.resolveExistingFilePath(eq(FileCategory.DATASETS), anyString())).thenAnswer(call -> base.resolve("datasets").resolve((String)call.getArgument(1)));
        when(files.resolveDatasetFilePath(anyString())).thenAnswer(call -> base.resolve("datasets").resolve((String)call.getArgument(0)));
        fence = new CleaningTransactionFence(base.toString());
        history = new DiscoveryQueryLedger(base.toString());
        ReflectionTestUtils.setField(history, "cleaningFence", fence);
        cleaning = new DataCleaningService(files, new DataProcessingService(new FileFilter()), new CleaningProcessingJobs());
        ReflectionTestUtils.setField(cleaning, "cleaningFence", fence);
        ReflectionTestUtils.setField(cleaning, "disclosureHistory", history);
        store = participant();
    }
    @AfterEach void close() { cleaning.shutdown(); }
    private CleaningTransactionStore participant() throws Exception {
        return new CleaningTransactionStore(base.toString(), files, cleaning, fence, new ObjectMapper());
    }
    private Path fixture(String name) throws Exception {
        return Files.writeString(base.resolve("datasets").resolve(name), "Age,Name\n" + "20, A \n".repeat(12));
    }
    private CleaningTransactionDTO.File plan(Path path) throws Exception {
        var options = new DataCleaningOptionsDTO(); options.setTrimWhitespace(true);
        return new CleaningTransactionDTO.File(path.getFileName().toString(), DiscoveryDatasetVersion.fingerprint(path), options);
    }
    private String id() { return UUID.randomUUID().toString(); }

    @Test void prepareIsInvisibleAndAbortRestoresEveryAppliedFileAfterRestart() throws Exception {
        Path a = fixture("a.csv"), b = fixture("b.csv");
        byte[] before = Files.readAllBytes(a);
        String id = id(); var request = new CleaningTransactionDTO.Prepare(List.of(plan(a), plan(b)));
        assertThat(store.prepare(id,"alice","hash",request).state()).isEqualTo("PREPARED");
        assertThat(Files.readAllBytes(a)).isEqualTo(before);
        assertThatThrownBy(() -> history.begin(a)).isInstanceOf(CleaningTransactionFence.Busy.class);
        assertThat(store.action(id,"alice","apply").state()).isEqualTo("APPLIED");
        assertThat(Files.readAllBytes(a)).isNotEqualTo(before);
        assertThat(Files.readAllBytes(b)).isNotEqualTo(before);
        var restarted = participant(); restarted.recoverFences();
        assertThat(fence.blocked()).isTrue();
        assertThat(restarted.action(id,"alice","abort").state()).isEqualTo("ABORTED");
        assertThat(Files.readAllBytes(a)).isEqualTo(before);
        assertThat(Files.readAllBytes(b)).isEqualTo(before);
        assertThat(fence.blocked()).isFalse();
        assertThat(restarted.action(id,"alice","abort").state()).isEqualTo("ABORTED");
        assertThatThrownBy(() -> restarted.action(id,"alice","commit")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void commitAndLostRepliesAreIdempotentAndCannotBeReversed() throws Exception {
        Path a=fixture("a.csv"); String id=id(); var request=new CleaningTransactionDTO.Prepare(List.of(plan(a)));
        store.prepare(id,"alice","hash",request);
        assertThat(store.prepare(id,"alice","hash",request).state()).isEqualTo("PREPARED");
        assertThatThrownBy(() -> store.prepare(id,"alice","other",request)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.action(id,"bob","apply")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        store.action(id,"alice","apply"); store.action(id,"alice","apply");
        store.action(id,"alice","commit"); store.action(id,"alice","commit");
        assertThat(fence.blocked()).isFalse();
        assertThat(Files.readString(a)).doesNotContain(" A ");
        assertThatThrownBy(() -> store.action(id,"alice","abort")).isInstanceOf(IllegalArgumentException.class);
        assertThat(history.begin(a)).isNotNull();
    }

    @Test void staleSourceFailsPreparationWithoutChangingAnyFile() throws Exception {
        Path a=fixture("a.csv"), b=fixture("b.csv"); var request=new CleaningTransactionDTO.Prepare(List.of(plan(a),plan(b)));
        Files.writeString(b,"Age\n30\n"); String id=id();
        assertThatThrownBy(() -> store.prepare(id,"alice","hash",request)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(a)).contains(" A ");
        assertThat(store.action(id,"alice","abort").state()).isEqualTo("ABORTED");
        assertThat(fence.blocked()).isFalse();
    }

    @Test void partialApplyFailureIsRolledBackAndAnUnknownAbortPreventsLatePrepare() throws Exception {
        Path a=fixture("a.csv"), b=fixture("b.csv"); String id=id();
        store.prepare(id,"alice","hash",new CleaningTransactionDTO.Prepare(List.of(plan(a),plan(b))));
        Path stage=base.resolve("cleaning-transactions/journals").resolve(id).resolve("1.csv");
        Files.delete(stage);
        assertThatThrownBy(() -> store.action(id,"alice","apply")).isInstanceOf(java.io.IOException.class);
        assertThat(Files.readString(a)).doesNotContain(" A ");
        assertThat(store.action(id,"alice","abort").state()).isEqualTo("ABORTED");
        assertThat(Files.readString(a)).contains(" A ");
        String tombstone=id(); store.action(tombstone,"alice","abort");
        assertThat(store.prepare(tombstone,"alice","hash",new CleaningTransactionDTO.Prepare(List.of(plan(a)))).state()).isEqualTo("ABORTED");
    }

    @Test void anotherBatchCannotWriteAndLostJournalNeverReleasesFence() throws Exception {
        Path a=fixture("a.csv"); String first=id(), second=id();
        var request=new CleaningTransactionDTO.Prepare(List.of(plan(a)));
        store.prepare(first,"alice","hash",request);
        assertThatThrownBy(() -> store.prepare(second,"alice","hash",request)).isInstanceOf(CleaningTransactionFence.Busy.class);
        store.action(second,"alice","abort");
        assertThat(fence.blocked()).isTrue();
        Files.delete(base.resolve("cleaning-transactions/journals").resolve(first).resolve("journal.json"));
        assertThatThrownBy(() -> store.action(first,"alice","abort")).isInstanceOf(java.io.IOException.class);
        assertThat(fence.blocked()).isTrue();
    }

    @Test void rollbackDeletesNewExcelOutputsAndRestoresOverwrittenExcelOutputs() throws Exception {
        var plans = new ArrayList<CleaningTransactionDTO.File>();
        for (String name : List.of("new.xlsx", "existing.xlsx")) {
            Path path=base.resolve("datasets").resolve(name);
            try(var workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
                var sheet=workbook.createSheet("data"); sheet.createRow(0).createCell(0).setCellValue("Name");
                for(int row=1;row<=12;row++) sheet.createRow(row).createCell(0).setCellValue(" A ");
                try(var output=Files.newOutputStream(path)) {workbook.write(output);}
            }
            plans.add(plan(path));
        }
        Path existing=Files.writeString(base.resolve("datasets/existing_cleaned.csv"),"Name\nBefore\n");
        String id=id(); store.prepare(id,"alice","hash",new CleaningTransactionDTO.Prepare(plans));
        store.action(id,"alice","apply");
        assertThat(Files.exists(base.resolve("datasets/new_cleaned.csv"))).isTrue();
        store.action(id,"alice","abort");
        assertThat(Files.exists(base.resolve("datasets/new_cleaned.csv"))).isFalse();
        assertThat(Files.readString(existing)).isEqualTo("Name\nBefore\n");
    }

    @Test void lostApplyAcknowledgementCanResumeFromAnApplyingJournal() throws Exception {
        Path a=fixture("a.csv"); String id=id();
        store.prepare(id,"alice","hash",new CleaningTransactionDTO.Prepare(List.of(plan(a))));
        store.action(id,"alice","apply");
        Path journal=base.resolve("cleaning-transactions/journals").resolve(id).resolve("journal.json");
        ObjectMapper mapper=new ObjectMapper(); var saved=mapper.readValue(journal.toFile(),CleaningTransactionStore.Journal.class);
        mapper.writeValue(journal.toFile(),new CleaningTransactionStore.Journal(id,"alice","hash",CleaningTransactionStore.State.APPLYING,saved.entries(),saved.updatedAt()));
        var restarted=participant(); restarted.recoverFences();
        assertThat(restarted.action(id,"alice","apply").state()).isEqualTo("APPLIED");
        assertThat(restarted.action(id,"alice","commit").state()).isEqualTo("COMMITTED");
    }
}
