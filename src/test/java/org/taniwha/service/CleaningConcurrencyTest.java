package org.taniwha.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taniwha.dto.*;
import org.taniwha.model.FileCategory;
import org.taniwha.security.FileFilter;
import org.taniwha.service.jobs.CleaningProcessingJobs;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.taniwha.dto.RowFilterOptionsDTO.*;

class CleaningConcurrencyTest {
    @TempDir Path directory;
    private FileService files(Path path) {
        var files=mock(FileService.class);
        when(files.resolveExistingFilePath(FileCategory.DATASETS,path.getFileName().toString())).thenReturn(path);
        return files;
    }
    private DataCleaningOptionsDTO filter(Operator operator,String value) {
        var opts=new DataCleaningOptionsDTO(); opts.setFilterRows(true);
        opts.setRowFilter(new RowFilterOptionsDTO(Action.REMOVE,Match.ALL,InvalidPolicy.FAIL,
                List.of(new Rule("Age",Type.INTEGER,operator,List.of(value),false,null)))); return opts;
    }
    @Test void simultaneousCleaningRequestsDoNotOverwriteEachOthersSelections() throws Exception {
        var path=directory.resolve("cohort.csv"); var source=new StringBuilder("Age\n");
        for(int age=14;age<=27;age++) source.append(age).append('\n');
        Files.writeString(path,source);
        var processing=spy(new DataProcessingService(mock(FileFilter.class)));
        var firstRead=new CountDownLatch(1); var releaseFirst=new CountDownLatch(1);
        var secondAttempt=new CountDownLatch(1); var secondRead=new CountDownLatch(1); var reads=new AtomicInteger();
        doAnswer(call->{
            if(reads.incrementAndGet()==1) { firstRead.countDown(); if(!releaseFirst.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("Test reader timed out"); }
            else secondRead.countDown();
            return call.callRealMethod();
        }).when(processing).extractDataFromPath(path);
        var service=new DataCleaningService(files(path),processing,new CleaningProcessingJobs());
        var callers=Executors.newFixedThreadPool(2);
        try {
            var first=callers.submit(()->service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",filter(Operator.LT,"16")));
            assertThat(firstRead.await(5,TimeUnit.SECONDS)).isTrue();
            var second=callers.submit(()->{secondAttempt.countDown(); service.cleanInPlace(FileCategory.DATASETS,"cohort.csv",filter(Operator.GT,"25"));});
            assertThat(secondAttempt.await(5,TimeUnit.SECONDS)).isTrue();
            assertThat(secondRead.await(150,TimeUnit.MILLISECONDS)).isFalse();
            releaseFirst.countDown(); first.get(5,TimeUnit.SECONDS); second.get(5,TimeUnit.SECONDS);
            assertThat(Files.readAllLines(path)).containsExactly("Age","16","17","18","19","20","21","22","23","24","25");
            try(var entries=Files.list(directory)) { assertThat(entries.map(file->file.getFileName().toString()).toList()).containsExactly("cohort.csv"); }
        } finally { releaseFirst.countDown(); callers.shutdownNow(); service.shutdown(); }
    }
    @Test void rejectedSubmissionDoesNotRetainAnUnreachableRunningJob() {
        var jobs=new CleaningProcessingJobs();
        var service=new DataCleaningService(mock(FileService.class),mock(DataProcessingService.class),jobs);
        service.shutdown(); String job=jobs.createJob();
        assertThatThrownBy(()->service.startCleanJob(job,FileCategory.DATASETS,"cohort.csv",filter(Operator.LT,"17")))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(jobs.getJob(job)).isNull();
    }
    @Test void saturatedQueueRejectsNewWorkWithoutCreatingOrphanJobs() throws Exception {
        var path=directory.resolve("queue.csv"); Files.writeString(path,"Age\n17\n");
        var processing=mock(DataProcessingService.class); var entered=new CountDownLatch(1); var release=new CountDownLatch(1);
        when(processing.extractDataFromPath(path)).thenAnswer(call->{
            entered.countDown();
            if(!release.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("Test reader timed out");
            return List.of(new java.util.LinkedHashMap<>(java.util.Map.of("Age","17")));
        });
        var jobs=new CleaningProcessingJobs(); var service=new DataCleaningService(files(path),processing,jobs);
        var opts=new DataCleaningOptionsDTO(); opts.setTrimWhitespace(true);
        try {
            for(int index=0;index<34;index++) service.startCleanJob(jobs.createJob(),FileCategory.DATASETS,"queue.csv",opts);
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            String rejected=jobs.createJob();
            assertThatThrownBy(()->service.startCleanJob(rejected,FileCategory.DATASETS,"queue.csv",opts)).isInstanceOf(RejectedExecutionException.class);
            assertThat(jobs.getJob(rejected)).isNull();
        } finally {release.countDown(); service.shutdown();}
    }
    @Test void columnsCreatedInLaterRowsAreIncludedInBothPreviewAndOutput() throws Exception {
        var path=directory.resolve("split.csv"); Files.writeString(path,"Name\nalpha\n\"beta,gamma\"\n");
        var service=new DataCleaningService(files(path),new DataProcessingService(mock(FileFilter.class)),new CleaningProcessingJobs());
        var opts=new DataCleaningOptionsDTO(); opts.setSplitColumn(true); opts.setColumnToSplit("Name"); opts.setSplitDelimiter(",");
        opts.setNewColumnNames(List.of("First","Second"));
        try {
            assertThat(service.validateCleaning(FileCategory.DATASETS,"split.csv",opts).getOutputColumns()).isEqualTo(3);
            service.cleanInPlace(FileCategory.DATASETS,"split.csv",opts);
            assertThat(Files.readAllLines(path).get(0)).contains("Second");
            assertThat(Files.readString(path)).contains("gamma");
        } finally {service.shutdown();}
    }
}
