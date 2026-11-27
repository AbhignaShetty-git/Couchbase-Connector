package com.yourcompany.couchbase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.boomi.connector.api.GroupingExpression;
import com.boomi.connector.api.GroupingOperator;
import com.boomi.connector.api.QueryFilter;
import com.boomi.connector.api.SimpleExpression;
import com.boomi.connector.api.Sort;
import com.couchbase.client.java.json.JsonArray;

import org.junit.Test;

public class QueryFilterTranslatorTest {

    private static SimpleExpression condition(String property, String operator, String... args) {
        return new SimpleExpression().withProperty(property).withOperator(operator).withArguments(args);
    }

    private static QueryFilter filter(com.boomi.connector.api.Expression expression) {
        return new QueryFilter().withExpression(expression);
    }

    @Test
    public void noFilterAddsNothing() {
        QueryFilterTranslator.Clauses clauses = QueryFilterTranslator.translate(null);
        assertEquals("", clauses.where);
        assertEquals("", clauses.orderBy);
    }

    @Test
    public void equalsBindsStringValueAsParameter() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("name", "EQUALS", "Acme")));
        assertEquals(" WHERE `name` = $f0", clauses.where);
        assertEquals("Acme", clauses.parameters.get("f0"));
    }

    @Test
    public void plainNumberIsBoundAsNumber() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("total", "GREATER_THAN", "42")));
        assertEquals(" WHERE `total` > $f0", clauses.where);
        assertEquals(42L, clauses.parameters.get("f0"));
    }

    @Test
    public void decimalNumberIsBoundAsDouble() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("price", "LESS_THAN", "-1.5")));
        assertEquals(-1.5, clauses.parameters.get("f0"));
    }

    @Test
    public void leadingZeroStaysText() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("zip", "EQUALS", "02134")));
        assertEquals("02134", clauses.parameters.get("f0"));
    }

    @Test
    public void dottedPathIsQuotedPerSegment() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("customer.name", "LIKE", "Ac%")));
        assertEquals(" WHERE `customer`.`name` LIKE $f0", clauses.where);
    }

    @Test
    public void nullChecksAddNoParameters() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("notes", "IS_NULL")));
        assertEquals(" WHERE `notes` IS NULL", clauses.where);
        assertEquals(0, clauses.parameters.getNames().size());
    }

    @Test
    public void rangeUsesTwoParameters() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("qty", "RANGE", "1", "9")));
        assertEquals(" WHERE `qty` BETWEEN $f0 AND $f1", clauses.where);
        assertEquals(1L, clauses.parameters.get("f0"));
        assertEquals(9L, clauses.parameters.get("f1"));
    }

    @Test
    public void inListBecomesOneArrayParameter() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("code", "IN_LIST", "a, b,3")));
        assertEquals(" WHERE `code` IN $f0", clauses.where);
        JsonArray values = (JsonArray) clauses.parameters.get("f0");
        assertEquals(3, values.size());
        assertEquals("a", values.get(0));
        assertEquals(3L, values.get(2));
    }

    @Test
    public void groupingNestsAndOrWithParentheses() {
        GroupingExpression inner = new GroupingExpression().withOperator(GroupingOperator.OR)
                .withNestedExpressions(condition("b", "GREATER_THAN", "2"), condition("c", "IS_NULL"));
        GroupingExpression outer = new GroupingExpression().withOperator(GroupingOperator.AND)
                .withNestedExpressions(condition("a", "EQUALS", "x"), inner);

        QueryFilterTranslator.Clauses clauses = QueryFilterTranslator.translate(filter(outer));

        assertEquals(" WHERE (`a` = $f0 AND (`b` > $f1 OR `c` IS NULL))", clauses.where);
    }

    @Test
    public void emptyGroupAddsNoCondition() {
        GroupingExpression empty = new GroupingExpression().withOperator(GroupingOperator.AND);
        QueryFilterTranslator.Clauses clauses = QueryFilterTranslator.translate(filter(empty));
        assertEquals("", clauses.where);
    }

    @Test
    public void sortDescendingBuildsOrderBy() {
        QueryFilter withSort = new QueryFilter()
                .withSort(new Sort().withProperty("total").withSortOrder("desc"));
        QueryFilterTranslator.Clauses clauses = QueryFilterTranslator.translate(withSort);
        assertEquals(" ORDER BY `total` DESC", clauses.orderBy);
    }

    @Test
    public void multipleSortsKeepTheirOrder() {
        QueryFilter withSort = new QueryFilter().withSort(
                new Sort().withProperty("city").withSortOrder("asc"),
                new Sort().withProperty("total").withSortOrder("desc"));
        QueryFilterTranslator.Clauses clauses = QueryFilterTranslator.translate(withSort);
        assertEquals(" ORDER BY `city` ASC, `total` DESC", clauses.orderBy);
    }

    @Test(expected = IllegalArgumentException.class)
    public void fieldNameWithSqlCharactersIsRejected() {
        QueryFilterTranslator.translate(filter(condition("name; DROP", "EQUALS", "x")));
    }

    @Test(expected = IllegalArgumentException.class)
    public void unknownOperatorIsRejected() {
        QueryFilterTranslator.translate(filter(condition("name", "CONTAINS", "x")));
    }

    @Test(expected = IllegalArgumentException.class)
    public void missingArgumentIsRejected() {
        QueryFilterTranslator.translate(filter(condition("name", "EQUALS")));
    }

    @Test(expected = IllegalArgumentException.class)
    public void unknownSortOrderIsRejected() {
        QueryFilterTranslator.translate(new QueryFilter()
                .withSort(new Sort().withProperty("total").withSortOrder("sideways")));
    }

    @Test
    public void valuesNeverAppearInTheSqlText() {
        QueryFilterTranslator.Clauses clauses =
                QueryFilterTranslator.translate(filter(condition("name", "EQUALS", "x' OR '1'='1")));
        assertTrue(!clauses.where.contains("OR '1'"));
        assertEquals("x' OR '1'='1", clauses.parameters.get("f0"));
    }
}
