package org.taniwha.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

@Getter
@AllArgsConstructor
public class CleaningValidationResponseDTO {
    public int getColumnRemovalVersion() { return 1; }
    public int getMissingValueRemovalVersion() { return 1; }
    public int getRowFilterColumnAliasesVersion() { return 1; }
    private boolean valid;
    private int inputRows;
    private int outputRows;
    private int outputColumns;
    private boolean rowFilterApplied;
    private String sourceVersion;

    public CleaningValidationResponseDTO(boolean valid, int inputRows, int outputRows, int outputColumns) {
        this(valid,inputRows,outputRows,outputColumns,false,null);
    }

    public CleaningValidationResponseDTO(boolean valid, int inputRows, int outputRows, int outputColumns, boolean rowFilterApplied) {
        this(valid,inputRows,outputRows,outputColumns,rowFilterApplied,null);
    }

    public int getCleaningBatchProtocolVersion() { return 1; }

    public int getRetainedCohortPolicyVersion() {
        return 1;
    }
}
