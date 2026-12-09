package org.taniwha.dto;

import java.util.List;

public record RowFilterOptionsDTO(Action action, Match match, InvalidPolicy invalidPolicy, List<Rule> rules) {
    public RowFilterOptionsDTO {
        rules = rules == null ? null : List.copyOf(rules);
    }
    public enum Action { REMOVE, KEEP }
    public enum Match { ALL, ANY }
    public enum InvalidPolicy { KEEP, REMOVE, FAIL }
    public enum Type { INTEGER, DECIMAL, CATEGORY, DATE }
    public enum Operator { EQ, NE, LT, LTE, GT, GTE, BETWEEN, NOT_BETWEEN, IN, NOT_IN, IS_MISSING, IS_NOT_MISSING }
    public record Rule(String column, Type type, Operator operator, List<String> values,
                       boolean ignoreCase, String dateFormat) {
        public Rule {
            values = values == null ? null : List.copyOf(values);
        }
    }
}
