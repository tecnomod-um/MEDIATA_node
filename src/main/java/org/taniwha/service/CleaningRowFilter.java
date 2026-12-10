package org.taniwha.service;

import org.taniwha.dto.RowFilterOptionsDTO;
import org.taniwha.util.NumberUtil;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;
import static org.taniwha.dto.RowFilterOptionsDTO.*;

/** Compiled once per file; filtering precedes value-changing cleaning operations. */
final class CleaningRowFilter {
    private record Compiled(Rule rule, Predicate<String> matches) { }
    private CleaningRowFilter() { }

    static List<Map<String,String>> apply(List<Map<String,String>> rows, RowFilterOptionsDTO options) {
        if (options == null || options.action() == null || options.match() == null || options.invalidPolicy() == null
                || options.rules() == null || options.rules().isEmpty() || options.rules().size() > 20)
            throw new IllegalArgumentException("Row filtering requires an action, match mode, invalid-value policy and 1 to 20 rules.");
        var headers = new HashSet<String>();
        for (var row : rows) headers.addAll(row.keySet());
        var rules = options.rules().stream().map(CleaningRowFilter::compile)
                .map(rule -> rows.isEmpty() ? rule : bindColumn(rule, headers)).toList();
        var output = new ArrayList<Map<String,String>>();
        int rowNumber = 1;
        for (var row : rows) {
            rowNumber++;
            boolean all = true, any = false, invalid = false;
            for (var rule : rules) {
                try {
                    boolean matches = rule.matches().test(row.get(rule.rule().column()));
                    all &= matches;
                    any |= matches;
                } catch (IllegalArgumentException badValue) {
                    if (options.invalidPolicy() == InvalidPolicy.FAIL)
                        throw new IllegalArgumentException("Missing or invalid " + rule.rule().type().name().toLowerCase(Locale.ROOT)
                                + " in row " + rowNumber + ", column '" + rule.rule().column() + "'.");
                    invalid = true;
                }
            }
            boolean keep;
            if (invalid) keep = options.invalidPolicy() == InvalidPolicy.KEEP;
            else {
                boolean matched = options.match() == Match.ALL ? all : any;
                keep = options.action() == Action.KEEP ? matched : !matched;
            }
            if (keep) output.add(row);
        }
        return output;
    }

    private static Compiled bindColumn(Compiled compiled, Set<String> headers) {
        Rule rule = compiled.rule();
        var candidates = new LinkedHashSet<String>();
        candidates.add(rule.column()); candidates.addAll(rule.alternativeColumns());
        var matches = candidates.stream().filter(headers::contains).toList();
        if (matches.isEmpty()) throw new IllegalArgumentException("Row filter column not found: " + rule.column());
        if (matches.size() > 1) throw new IllegalArgumentException("Row filter matches multiple columns. Use unambiguous column names for this dataset.");
        return new Compiled(new Rule(matches.get(0), rule.type(), rule.operator(), rule.values(), rule.ignoreCase(), rule.dateFormat()), compiled.matches());
    }

    private static Compiled compile(Rule rule) {
        if (rule == null || rule.column() == null || rule.column().isBlank() || rule.column().length() > 500
                || rule.type() == null || rule.operator() == null)
            throw new IllegalArgumentException("Every row filter requires a column, type and operator.");
        if (rule.alternativeColumns().size() > 20 || rule.alternativeColumns().stream()
                .anyMatch(column -> column.isBlank() || column.length() > 500))
            throw new IllegalArgumentException("Use at most 20 nonblank alternative column names, up to 500 characters each.");
        var operator = rule.operator();
        boolean missing = operator == Operator.IS_MISSING || operator == Operator.IS_NOT_MISSING;
        boolean set = operator == Operator.IN || operator == Operator.NOT_IN;
        boolean range = operator == Operator.BETWEEN || operator == Operator.NOT_BETWEEN;
        if (rule.type() == Type.CATEGORY && !Set.of(Operator.EQ,Operator.NE,Operator.IN,Operator.NOT_IN,Operator.IS_MISSING,Operator.IS_NOT_MISSING).contains(operator)
                || rule.type() != Type.CATEGORY && set)
            throw new IllegalArgumentException("Operator is not supported for the selected row filter type.");
        List<String> raw = rule.values() == null ? List.of() : rule.values();
        if (raw.size() > 100 || (missing ? !raw.isEmpty() : set ? raw.isEmpty() : raw.size() != (range ? 2 : 1)))
            throw new IllegalArgumentException("Incorrect number of row filter values.");
        return switch (rule.type()) {
            case CATEGORY -> compileValues(rule, value -> rule.ignoreCase() ? value.toLowerCase(Locale.ROOT) : value,
                    value -> rule.ignoreCase() ? value.toLowerCase(Locale.ROOT) : value);
            case DATE -> {
                DateTimeFormatter dates = dateFormatter(rule.dateFormat());
                yield compileValues(rule, value -> date(value, dates),
                        value -> date(value, DateTimeFormatter.ISO_LOCAL_DATE));
            }
            case INTEGER, DECIMAL -> compileValues(rule, value -> number(rule.type(), value), value -> number(rule.type(), value));
        };
    }

    private static <T extends Comparable<? super T>> Compiled compileValues(
            Rule rule, Function<String,T> cellParser, Function<String,T> comparisonParser) {
        var values = new ArrayList<T>();
        for (String value : rule.values() == null ? List.<String>of() : rule.values()) {
            if (value == null || value.isBlank() || value.length() > 2048)
                throw new IllegalArgumentException("Row filter values cannot be blank and are limited to 2048 characters.");
            try {
                values.add(comparisonParser.apply(value.trim()));
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid comparison value for row filter column '" + rule.column() + "'.");
            }
        }
        if ((rule.operator() == Operator.BETWEEN || rule.operator() == Operator.NOT_BETWEEN)
                && values.get(0).compareTo(values.get(1)) > 0)
            throw new IllegalArgumentException("Row filter lower bound must not exceed its upper bound.");
        List<T> comparisons = List.copyOf(values);
        return new Compiled(rule, raw -> {
            boolean missing = raw == null || raw.isBlank();
            if (rule.operator() == Operator.IS_MISSING) return missing;
            if (rule.operator() == Operator.IS_NOT_MISSING) return !missing;
            if (missing) throw new IllegalArgumentException("Missing filter value");
            return matches(rule.operator(), cellParser.apply(raw.trim()), comparisons);
        });
    }

    private static <T extends Comparable<? super T>> boolean matches(Operator operator, T value, List<T> comparisons) {
        if (operator == Operator.IN || operator == Operator.NOT_IN) {
            boolean found = comparisons.stream().anyMatch(candidate -> value.compareTo(candidate) == 0);
            return operator == Operator.IN ? found : !found;
        }
        int comparison = value.compareTo(comparisons.get(0));
        return switch (operator) {
            case EQ -> comparison == 0;
            case NE -> comparison != 0;
            case LT -> comparison < 0;
            case LTE -> comparison <= 0;
            case GT -> comparison > 0;
            case GTE -> comparison >= 0;
            case BETWEEN -> comparison >= 0 && value.compareTo(comparisons.get(1)) <= 0;
            case NOT_BETWEEN -> comparison < 0 || value.compareTo(comparisons.get(1)) > 0;
            default -> throw new IllegalArgumentException("Unsupported row filter operator.");
        };
    }

    private static BigDecimal number(Type type, String value) {
        try {
            BigDecimal number = NumberUtil.parseDecimal(value);
            if (type == Type.INTEGER && number.stripTrailingZeros().scale() > 0)
                throw new IllegalArgumentException("Not an integer");
            return number;
        } catch (java.text.ParseException | ArithmeticException invalid) {
            throw new IllegalArgumentException("Invalid numeric filter value", invalid);
        }
    }

    private static LocalDate date(String value, DateTimeFormatter format) {
        try {
            return LocalDate.parse(value, format);
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new IllegalArgumentException("Invalid date filter value", invalid);
        }
    }

    private static DateTimeFormatter dateFormatter(String format) {
        String pattern = switch (Objects.toString(format,"YYYY-MM-DD")) {
            case "YYYY-MM-DD" -> "uuuu-MM-dd";
            case "DD/MM/YYYY" -> "dd/MM/uuuu";
            case "MM/DD/YYYY" -> "MM/dd/uuuu";
            case "YYYY/MM/DD" -> "uuuu/MM/dd";
            case "DD-MM-YYYY" -> "dd-MM-uuuu";
            case "MM-DD-YYYY" -> "MM-dd-uuuu";
            default -> throw new IllegalArgumentException("Unsupported row filter date format.");
        };
        return DateTimeFormatter.ofPattern(pattern,Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    }
}
