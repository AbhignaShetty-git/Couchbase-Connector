package com.yourcompany.couchbase;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import com.boomi.connector.api.Expression;
import com.boomi.connector.api.GroupingExpression;
import com.boomi.connector.api.GroupingOperator;
import com.boomi.connector.api.QueryFilter;
import com.boomi.connector.api.SimpleExpression;
import com.boomi.connector.api.Sort;
import com.couchbase.client.java.json.JsonArray;
import com.couchbase.client.java.json.JsonObject;

/**
 * Turns the filter and sort criteria from Boomi's query builder into SQL++ clauses.
 *
 * <p>Safety: field names are checked against a strict identifier pattern and quoted with backticks,
 * and every value is passed as a named parameter ($f0, $f1, ...), so user input never becomes SQL
 * text. Operator ids must match the ones declared in the connector descriptor.
 *
 * <p>Value typing: a value that looks like a plain number (for example 42 or -1.5) is sent as a
 * number; anything else is sent as a string. A value such as 02134 stays a string, so zip-code-like
 * text is not changed.
 */
final class QueryFilterTranslator {

    /** The generated clauses and the parameters they reference. */
    static final class Clauses {
        /** Either an empty string or " WHERE ...". */
        final String where;
        /** Either an empty string or " ORDER BY ...". */
        final String orderBy;
        /** Values for the $fN placeholders. */
        final JsonObject parameters;

        Clauses(String where, String orderBy, JsonObject parameters) {
            this.where = where;
            this.orderBy = orderBy;
            this.parameters = parameters;
        }

        boolean hasWhere() {
            return !where.isEmpty();
        }

        boolean hasOrderBy() {
            return !orderBy.isEmpty();
        }
    }

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern PLAIN_NUMBER = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?");

    private final JsonObject _parameters = JsonObject.create();
    private int _nextParameter;

    private QueryFilterTranslator() {
    }

    /** Translates a filter (may be null, meaning no criteria) into SQL++ clauses. */
    static Clauses translate(QueryFilter filter) {
        return new QueryFilterTranslator().run(filter);
    }

    private Clauses run(QueryFilter filter) {
        if (filter == null) {
            return new Clauses("", "", _parameters);
        }
        String where = "";
        if (filter.getExpression() != null) {
            String condition = expression(filter.getExpression());
            if (condition != null) {
                where = " WHERE " + condition;
            }
        }
        return new Clauses(where, orderBy(filter.getSort()), _parameters);
    }

    /** Returns the SQL for an expression, or null for an empty group (which adds no condition). */
    private String expression(Expression expression) {
        if (expression instanceof SimpleExpression) {
            return simple((SimpleExpression) expression);
        }
        if (expression instanceof GroupingExpression) {
            return grouping((GroupingExpression) expression);
        }
        throw new IllegalArgumentException("Unsupported filter expression: " + expression.getClass().getSimpleName());
    }

    private String grouping(GroupingExpression group) {
        List<String> parts = new ArrayList<>();
        for (Expression nested : group.getNestedExpressions()) {
            String part = expression(nested);
            if (part != null) {
                parts.add(part);
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        String joiner = group.getOperator() == GroupingOperator.OR ? " OR " : " AND ";
        return "(" + String.join(joiner, parts) + ")";
    }

    private String simple(SimpleExpression expression) {
        String column = column(expression.getProperty());
        String operator = expression.getOperator();
        List<String> args = expression.getArguments();
        if (operator == null) {
            throw new IllegalArgumentException("A filter condition has no operator");
        }
        switch (operator) {
            case "IS_NULL":
                return column + " IS NULL";
            case "IS_NOT_NULL":
                return column + " IS NOT NULL";
            case "EQUALS":
                return column + " = " + bind(argument(operator, args, 0));
            case "NOT_EQUALS":
                return column + " != " + bind(argument(operator, args, 0));
            case "GREATER_THAN":
                return column + " > " + bind(argument(operator, args, 0));
            case "LESS_THAN":
                return column + " < " + bind(argument(operator, args, 0));
            case "GREATER_THAN_OR_EQUALS":
                return column + " >= " + bind(argument(operator, args, 0));
            case "LESS_THAN_OR_EQUALS":
                return column + " <= " + bind(argument(operator, args, 0));
            case "LIKE":
                return column + " LIKE " + bind(argument(operator, args, 0));
            case "NOT_LIKE":
                return column + " NOT LIKE " + bind(argument(operator, args, 0));
            case "IN_LIST":
                return column + " IN " + bindList(argument(operator, args, 0));
            case "NOT_IN_LIST":
                return column + " NOT IN " + bindList(argument(operator, args, 0));
            case "RANGE":
                return column + " BETWEEN " + bind(argument(operator, args, 0))
                        + " AND " + bind(argument(operator, args, 1));
            default:
                throw new IllegalArgumentException("Unsupported filter operator: " + operator);
        }
    }

    private String orderBy(List<Sort> sorts) {
        if (sorts == null || sorts.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (Sort sort : sorts) {
            String direction = sort.getSortOrder();
            if ("asc".equals(direction)) {
                parts.add(column(sort.getProperty()) + " ASC");
            } else if ("desc".equals(direction)) {
                parts.add(column(sort.getProperty()) + " DESC");
            } else {
                throw new IllegalArgumentException("Unsupported sort order: " + direction);
            }
        }
        return " ORDER BY " + String.join(", ", parts);
    }

    /** Quotes a field path such as customer.name as `customer`.`name`, rejecting anything unsafe. */
    static String column(String property) {
        if (property == null || property.isEmpty()) {
            throw new IllegalArgumentException("A filter or sort is missing its field name");
        }
        List<String> quoted = new ArrayList<>();
        for (String segment : property.split("\\.", -1)) {
            if (!IDENTIFIER.matcher(segment).matches()) {
                throw new IllegalArgumentException("Field name '" + property
                        + "' may only contain letters, digits, underscores, and dots");
            }
            quoted.add("`" + segment + "`");
        }
        return String.join(".", quoted);
    }

    private static String argument(String operator, List<String> args, int index) {
        if (args == null || args.size() <= index) {
            throw new IllegalArgumentException("Operator " + operator + " needs more values than were supplied");
        }
        return args.get(index);
    }

    /** Adds a value as a named parameter and returns its placeholder. */
    private String bind(String value) {
        String name = "f" + _nextParameter++;
        _parameters.put(name, typed(value));
        return "$" + name;
    }

    /** Adds a comma-separated list as one array parameter and returns its placeholder. */
    private String bindList(String commaSeparated) {
        JsonArray values = JsonArray.create();
        for (String item : commaSeparated.split(",")) {
            values.add(typed(item.trim()));
        }
        String name = "f" + _nextParameter++;
        _parameters.put(name, values);
        return "$" + name;
    }

    private static Object typed(String value) {
        if (PLAIN_NUMBER.matcher(value).matches()) {
            if (value.contains(".")) {
                return Double.parseDouble(value);
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException tooLarge) {
                return value;
            }
        }
        return value;
    }
}
