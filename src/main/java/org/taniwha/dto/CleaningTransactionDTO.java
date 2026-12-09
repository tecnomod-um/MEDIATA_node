package org.taniwha.dto;

import java.util.List;

public final class CleaningTransactionDTO {
    private CleaningTransactionDTO() { }
    public record File(String name, String sourceVersion, DataCleaningOptionsDTO options) { }
    public record Prepare(List<File> files) { }
    public record Status(String transactionId, String state) { }
}
