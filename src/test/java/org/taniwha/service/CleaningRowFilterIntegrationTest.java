package org.taniwha.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taniwha.dto.*;
import org.taniwha.model.FileCategory;
import org.taniwha.security.FileFilter;
import org.taniwha.service.jobs.CleaningProcessingJobs;
import java.nio.file.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.taniwha.dto.RowFilterOptionsDTO.*;

class CleaningRowFilterIntegrationTest {
    @TempDir Path directory;
    DataCleaningService service(Path path) {
        var files=mock(FileService.class);
        when(files.resolveExistingFilePath(FileCategory.DATASETS,path.getFileName().toString())).thenReturn(path);
        return new DataCleaningService(files,new DataProcessingService(mock(FileFilter.class)),new CleaningProcessingJobs());
    }
    DataCleaningOptionsDTO options(String threshold) {
        var options=new DataCleaningOptionsDTO(); options.setFilterRows(true);
        options.setRowFilter(new RowFilterOptionsDTO(Action.REMOVE,Match.ALL,InvalidPolicy.FAIL,
                List.of(new Rule("Age",Type.DECIMAL,Operator.LT,List.of(threshold),false,null))));
        return options;
    }
    @Test void validatesWithoutWritingThenWritesExactSurvivorsAndPreservesHeaderWhenAllRemoved() throws Exception {
        var path=directory.resolve("ages.csv");
        Files.writeString(path,"Age;Group\n16,5;A\n17;B\n18.25;C\n19;D\n20;E\n21;F\n22;G\n");
        var service=service(path); var options=options("17");
        var preview=service.validateCleaning(FileCategory.DATASETS,"ages.csv",options);
        assertThat(preview.getInputRows()).isEqualTo(7); assertThat(preview.getOutputRows()).isEqualTo(6);
        assertThat(Files.readString(path)).contains("16,5;A");
        service.cleanInPlace(FileCategory.DATASETS,"ages.csv",options);
        assertThat(Files.readAllLines(path)).containsExactly("Age;Group","17;B","18.25;C","19;D","20;E","21;F","22;G");
        service.cleanInPlace(FileCategory.DATASETS,"ages.csv",options("100"));
        assertThat(Files.readAllLines(path)).containsExactly("Age;Group");
    }
    @Test void invalidInputNeverReplacesTheOriginalAndDisabledFiltersDoNothing() throws Exception {
        var path=directory.resolve("invalid.csv"); String original="Age;Group\n16;A\nunknown;B\n";
        Files.writeString(path,original); var service=service(path); var options=options("17");
        assertThatThrownBy(()->service.cleanInPlace(FileCategory.DATASETS,"invalid.csv",options)).isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.readString(path)).isEqualTo(original);
        options.setFilterRows(false); service.cleanInPlace(FileCategory.DATASETS,"invalid.csv",options);
        assertThat(Files.readString(path)).isEqualTo(original);
    }
    @Test void excelProducesFilteredCsvWithoutReplacingWorkbook() throws Exception {
        var path=directory.resolve("ages.xlsx");
        try(var workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
            var sheet=workbook.createSheet(); sheet.createRow(0).createCell(0).setCellValue("Age");
            sheet.createRow(1).createCell(0).setCellValue(16.5);
            for(int index=2;index<=7;index++) sheet.createRow(index).createCell(0).setCellValue(15.25+index);
            try(var out=Files.newOutputStream(path)) { workbook.write(out); }
        }
        byte[] before=Files.readAllBytes(path);
        service(path).cleanInPlace(FileCategory.DATASETS,"ages.xlsx",options("17"));
        assertThat(Files.readAllBytes(path)).isEqualTo(before);
        assertThat(Files.readAllLines(directory.resolve("ages_cleaned.csv"))).hasSize(7);
    }
}
