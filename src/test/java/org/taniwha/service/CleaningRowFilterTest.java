package org.taniwha.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.taniwha.dto.RowFilterOptionsDTO;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.taniwha.dto.RowFilterOptionsDTO.*;

class CleaningRowFilterTest {
    @Test void oneNumericRuleResolvesExplicitAgeColumnsAcrossDatasets() {
        var shared = new RowFilterOptionsDTO(Action.REMOVE, Match.ALL, InvalidPolicy.FAIL,
                List.of(new Rule("Age at injury", Type.DECIMAL, Operator.LT, List.of("18"), false, null,
                        List.of("AGEINJURY", "Age in years"))));
        for (String column : List.of("Age at injury", "AGEINJURY", "Age in years")) {
            var rows = List.of(Map.of(column,"17"), Map.of(column,"17.999"), Map.of(column,"18"),
                    Map.of(column,"18.0"), Map.of(column,"18,5"), Map.of(column,"25"));
            assertThat(CleaningRowFilter.apply(rows, shared)).containsExactlyElementsOf(rows.subList(2,6));
        }
    }
    @Test void alternateColumnNamesCannotSilentlyChooseBetweenTwoAgeFields() {
        var options = new RowFilterOptionsDTO(Action.REMOVE, Match.ALL, InvalidPolicy.KEEP,
                List.of(new Rule("Age at injury", Type.DECIMAL, Operator.LT, List.of("18"), false, null,
                        List.of("Age in years"))));
        assertThatThrownBy(() -> CleaningRowFilter.apply(List.of(Map.of("Age at injury","17","Age in years","25")),options))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("multiple columns");
        assertThatThrownBy(() -> CleaningRowFilter.apply(List.of(Map.of("Unknown age","17")),options))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not found");
    }
    Rule rule(Type type, Operator operator, String... values) {
        return new Rule("Age",type,operator,List.of(values),false,"DD/MM/YYYY");
    }
    List<Map<String,String>> apply(Action action, InvalidPolicy invalid, Rule... rules) {
        return CleaningRowFilter.apply(List.of(Map.of("Age","16"),Map.of("Age","17"),Map.of("Age","18")),
                new RowFilterOptionsDTO(action,Match.ALL,invalid,List.of(rules)));
    }
    @Test void removesUnderSeventeenWithoutMutatingValuesOrRows() {
        assertThat(apply(Action.REMOVE,InvalidPolicy.FAIL,rule(Type.INTEGER,Operator.LT,"17")))
                .extracting(row->row.get("Age")).containsExactly("17","18");
        assertThat(apply(Action.KEEP,InvalidPolicy.FAIL,rule(Type.INTEGER,Operator.GTE,"17")))
                .extracting(row->row.get("Age")).containsExactly("17","18");
    }
    @ParameterizedTest @CsvSource({"EQ,17", "NE,16|18", "LT,16", "LTE,16|17", "GT,18", "GTE,17|18"})
    void comparisonsHaveExplicitInclusiveBoundaries(Operator operator,String expected) {
        assertThat(apply(Action.KEEP,InvalidPolicy.FAIL,rule(Type.INTEGER,operator,"17")))
                .extracting(row->row.get("Age")).containsExactly(expected.split("\\|"));
    }
    @Test void rangesAndBooleanCombinationWork() {
        assertThat(apply(Action.KEEP,InvalidPolicy.FAIL,rule(Type.INTEGER,Operator.BETWEEN,"16","17"))).hasSize(2);
        assertThat(apply(Action.KEEP,InvalidPolicy.FAIL,rule(Type.INTEGER,Operator.NOT_BETWEEN,"16","17"))).hasSize(1);
        var rules=List.of(rule(Type.INTEGER,Operator.LT,"17"),rule(Type.INTEGER,Operator.GT,"17"));
        var rows=List.of(Map.of("Age","16"),Map.of("Age","17"),Map.of("Age","18"));
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.REMOVE,Match.ANY,InvalidPolicy.FAIL,rules)))
                .containsExactly(rows.get(1));
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.REMOVE,Match.ALL,InvalidPolicy.FAIL,rules))).containsExactlyElementsOf(rows);
    }
    @Test void decimalCommasScientificNotationAndLargeIntegersPreservePrecision() {
        var rows=List.of(Map.of("Age","16,999999999999999999"),Map.of("Age","17.000000000000000001"),Map.of("Age","1.8e1"));
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.REMOVE,Match.ALL,InvalidPolicy.FAIL,
                List.of(rule(Type.DECIMAL,Operator.LT,"17"))))).containsExactly(rows.get(1),rows.get(2));
        rows=List.of(Map.of("Age","9007199254740992"),Map.of("Age","9007199254740993"));
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.KEEP,Match.ALL,InvalidPolicy.FAIL,
                List.of(rule(Type.INTEGER,Operator.EQ,"9007199254740993"))))).containsExactly(rows.get(1));
    }
    @Test void categoriesSupportSetsCommasAndOptionalCaseFolding() {
        var rows=List.of(Map.of("Age"," A,B "),Map.of("Age","other"));
        var rule=new Rule("Age",Type.CATEGORY,Operator.IN,List.of("a,b","third"),true,null);
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.KEEP,Match.ALL,InvalidPolicy.FAIL,List.of(rule)))).containsExactly(rows.get(0));
        rule=new Rule("Age",Type.CATEGORY,Operator.NOT_IN,List.of("A,B"),false,null);
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.KEEP,Match.ALL,InvalidPolicy.FAIL,List.of(rule)))).containsExactly(rows.get(1));
    }
    @Test void datesUseExplicitFormatStrictCalendarAndInclusiveRange() {
        var rows=List.of(Map.of("Age","01/02/2024"),Map.of("Age","29/02/2024"),Map.of("Age","01/03/2024"));
        var rule=rule(Type.DATE,Operator.BETWEEN,"2024-02-01","2024-02-29");
        assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(Action.KEEP,Match.ALL,InvalidPolicy.FAIL,List.of(rule))))
                .containsExactly(rows.get(0),rows.get(1));
        assertThatThrownBy(()->CleaningRowFilter.apply(List.of(Map.of("Age","29/02/2023")),
                new RowFilterOptionsDTO(Action.REMOVE,Match.ALL,InvalidPolicy.FAIL,List.of(rule)))).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void invalidPolicyIsIndependentOfActionAndDoesNotHideBehindOtherRules() {
        for(var action:Action.values()) {
            var rows=List.of(Map.of("Age",""),Map.of("Age","NaN"),Map.of("Age","17.5"));
            var rule=rule(Type.INTEGER,Operator.LT,"17");
            assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(action,Match.ALL,InvalidPolicy.KEEP,List.of(rule)))).hasSize(3);
            assertThat(CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(action,Match.ALL,InvalidPolicy.REMOVE,List.of(rule)))).isEmpty();
            assertThatThrownBy(()->CleaningRowFilter.apply(rows,new RowFilterOptionsDTO(action,Match.ANY,InvalidPolicy.FAIL,
                    List.of(rule(Type.CATEGORY,Operator.NE,"never"),rule)))).isInstanceOf(IllegalArgumentException.class);
        }
        var missing=new HashMap<String,String>(); missing.put("Age",null);
        assertThat(CleaningRowFilter.apply(List.of(missing,Map.of("Age","17")),new RowFilterOptionsDTO(Action.REMOVE,Match.ALL,
                InvalidPolicy.FAIL,List.of(rule(Type.INTEGER,Operator.IS_MISSING))))).containsExactly(Map.of("Age","17"));
    }
    @Test void malformedRulesAndMissingColumnsFailBeforeFiltering() {
        for(var rule:List.of(rule(Type.INTEGER,Operator.BETWEEN,"20","17"),rule(Type.INTEGER,Operator.EQ,"NaN"),
                rule(Type.DATE,Operator.EQ,"2023-02-29"),rule(Type.CATEGORY,Operator.LT,"a"),rule(Type.INTEGER,Operator.IN,"1"),
                new Rule("absent",Type.INTEGER,Operator.LT,List.of("17"),false,null)))
            assertThatThrownBy(()->apply(Action.REMOVE,InvalidPolicy.FAIL,rule)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->CleaningRowFilter.apply(List.of(),null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->CleaningRowFilter.apply(List.of(),new RowFilterOptionsDTO(Action.KEEP,Match.ALL,InvalidPolicy.KEEP,
                Collections.nCopies(21,rule(Type.INTEGER,Operator.EQ,"17"))))).isInstanceOf(IllegalArgumentException.class);
    }
}
