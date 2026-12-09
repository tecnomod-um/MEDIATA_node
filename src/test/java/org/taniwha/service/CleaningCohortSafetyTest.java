package org.taniwha.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taniwha.dto.*;
import org.taniwha.model.FileCategory;
import org.taniwha.privacy.CleaningDisclosureBlockedException;
import org.taniwha.security.FileFilter;
import org.taniwha.service.jobs.CleaningProcessingJobs;
import org.taniwha.util.AggregateDisclosure;
import java.nio.file.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.taniwha.dto.RowFilterOptionsDTO.*;

class CleaningCohortSafetyTest {
    @TempDir Path directory;
    private final CleaningProcessingJobs jobs=new CleaningProcessingJobs();
    private Path fixture() throws Exception {
        var path=directory.resolve("cohort.csv"); var csv=new StringBuilder("Age;Group;Visit\n");
        for(int index=0;index<12;index++) csv.append(index).append(index<5?";A;":";B;").append(String.format("2024-01-%02d\n",index+1));
        Files.writeString(path,csv); return path;
    }
    private DataCleaningService service(Path path) {
        var files=mock(FileService.class);
        when(files.resolveExistingFilePath(FileCategory.DATASETS,path.getFileName().toString())).thenReturn(path);
        return new DataCleaningService(files,new DataProcessingService(mock(FileFilter.class)),jobs);
    }
    private DataCleaningOptionsDTO options(Action action,Match match,Rule... rules) {
        var opts=new DataCleaningOptionsDTO(); opts.setFilterRows(true);
        opts.setRowFilter(new RowFilterOptionsDTO(action,match,InvalidPolicy.FAIL,List.of(rules))); return opts;
    }
    private Rule age(Operator operator,int value) { return new Rule("Age",Type.DECIMAL,operator,List.of(Integer.toString(value)),false,null); }

    @Test void allProtectedRemainingSizesAreBlockedForBothActionsWithoutWritingOrReturningCounts() throws Exception {
        var path=fixture(); var service=service(path); byte[] original=Files.readAllBytes(path);
        for(int remaining=1;remaining<AggregateDisclosure.MIN_COUNT;remaining++) for(var action:Action.values()) {
            var opts=options(action,Match.ALL,age(action==Action.KEEP?Operator.LT:Operator.GTE,remaining));
            assertThatThrownBy(()->service.validateCleaning(FileCategory.DATASETS,"cohort.csv",opts)).isInstanceOf(CleaningDisclosureBlockedException.class);
            assertThatThrownBy(()->service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",opts)).isInstanceOf(CleaningDisclosureBlockedException.class);
            assertThat(Files.readAllBytes(path)).isEqualTo(original);
        }
    }
    @Test void emptyMinimumAndLargeOutputsAreAllowedEvenWithTinyRemovedComplement() throws Exception {
        var path=fixture(); var service=service(path);
        for(int retained:new int[]{0,AggregateDisclosure.MIN_COUNT,11,12}) {
            var response=service.validateCleaning(FileCategory.DATASETS,"cohort.csv",options(Action.KEEP,Match.ALL,age(Operator.LT,retained)));
            assertThat(response.getOutputRows()).isEqualTo(retained);
        }
        service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",options(Action.REMOVE,Match.ALL,age(Operator.EQ,0)));
        assertThat(Files.readAllLines(path)).hasSize(12);
    }
    @Test void individuallySafeConditionsCannotBeCombinedToLeaveFiveRows() throws Exception {
        var path=fixture(); var service=service(path);
        var lower=age(Operator.GTE,6); var upper=age(Operator.LTE,10);
        assertThat(service.validateCleaning(FileCategory.DATASETS,"cohort.csv",options(Action.KEEP,Match.ALL,lower)).getOutputRows()).isEqualTo(6);
        assertThat(service.validateCleaning(FileCategory.DATASETS,"cohort.csv",options(Action.KEEP,Match.ALL,upper)).getOutputRows()).isEqualTo(11);
        assertThatThrownBy(()->service.validateCleaning(FileCategory.DATASETS,"cohort.csv",options(Action.KEEP,Match.ALL,lower,upper)))
                .isInstanceOf(CleaningDisclosureBlockedException.class);
        assertThatThrownBy(()->service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",options(Action.REMOVE,Match.ANY,age(Operator.LT,6),age(Operator.GT,10))))
                .isInstanceOf(CleaningDisclosureBlockedException.class);
    }
    @Test void categoryDateAndSubsequentRequestsCannotBypassTheGuard() throws Exception {
        var path=fixture(); var service=service(path);
        for(var rule:List.of(new Rule("Group",Type.CATEGORY,Operator.EQ,List.of("A"),false,null),
                new Rule("Visit",Type.DATE,Operator.LTE,List.of("2024-01-05"),false,"YYYY-MM-DD")))
            assertThatThrownBy(()->service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",options(Action.KEEP,Match.ALL,rule)))
                    .isInstanceOf(CleaningDisclosureBlockedException.class);
        service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",options(Action.KEEP,Match.ALL,age(Operator.GTE,6)));
        byte[] retained=Files.readAllBytes(path);
        assertThatThrownBy(()->service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",options(Action.REMOVE,Match.ALL,age(Operator.EQ,6))))
                .isInstanceOf(CleaningDisclosureBlockedException.class);
        assertThat(Files.readAllBytes(path)).isEqualTo(retained);
    }
    @Test void guardUsesCompletePipelineAndAlsoProtectsLegacyRowRemoval() throws Exception {
        var path=directory.resolve("cohort.csv");
        Files.writeString(path,"Age\n17\n17\n18\n19\n20\n21\n22\n"); var service=service(path);
        var opts=options(Action.REMOVE,Match.ALL,age(Operator.GTE,22));
        assertThat(service.validateCleaning(FileCategory.DATASETS,"cohort.csv",opts).getOutputRows()).isEqualTo(6);
        opts.setRemoveDuplicates(true);
        assertThatThrownBy(()->service.validateCleaning(FileCategory.DATASETS,"cohort.csv",opts)).isInstanceOf(CleaningDisclosureBlockedException.class);
        opts.setFilterRows(false); opts.setRemoveDuplicates(false); opts.setRemoveRowsWithPattern(true);
        opts.setRowFilterColumn("Age"); opts.setRowFilterPattern("2[12]");
        assertThatThrownBy(()->service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",opts)).isInstanceOf(CleaningDisclosureBlockedException.class);
    }
    @Test void normalizationPrepassAndDirectAsyncSubmissionCannotBypassPrivacy() throws Exception {
        var path=fixture(); var service=service(path); byte[] original=Files.readAllBytes(path);
        var opts=options(Action.KEEP,Match.ALL,age(Operator.LT,5));
        assertThatThrownBy(()->service.getNormalizationStats(FileCategory.DATASETS,"cohort.csv",List.of("Age"),opts))
                .isInstanceOf(CleaningDisclosureBlockedException.class);
        String job=jobs.createJob(); service.startCleanJob(job,FileCategory.DATASETS,"cohort.csv",opts);
        long deadline=System.nanoTime()+java.time.Duration.ofSeconds(5).toNanos();
        while(jobs.getJob(job).getState()==CleaningProcessingJobs.State.RUNNING && System.nanoTime()<deadline) Thread.sleep(20);
        assertThat(jobs.getJob(job).getState()).isEqualTo(CleaningProcessingJobs.State.ERROR);
        assertThat(Files.readAllBytes(path)).isEqualTo(original);
    }
}
