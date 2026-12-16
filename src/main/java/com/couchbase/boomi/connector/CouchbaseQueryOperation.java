package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.Expression;
import com.boomi.connector.api.FilterData;
import com.boomi.connector.api.GroupingExpression;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.QueryFilter;
import com.boomi.connector.api.QueryRequest;
import com.boomi.connector.api.SimpleExpression;
import com.boomi.connector.util.BaseQueryOperation;
import com.boomi.connector.util.PayloadUtil;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.query.QueryOptions;
import com.couchbase.client.java.query.ReactiveQueryResult;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * SQL++ query operation.
 *
 * <p>Two ways to run a query:
 * <ul>
 *   <li><b>SQL++ Query set:</b> the statement runs as written, once. Named parameters such as
 *       {@code $custid} are bound from the filter: a filter property called {@code custid} supplies
 *       {@code $custid}. Nothing is added to the statement, so DML and DDL work too.</li>
 *   <li><b>SQL++ Query blank:</b> a SELECT is built from the filter against the object type (or the
 *       connection's bucket) and runs once.</li>
 * </ul>
 *
 * <p>adhoc (default false) keeps the statement prepared on the server. readonly (default false) makes the
 * server reject anything that is not a read.
 */
public class CouchbaseQueryOperation extends BaseQueryOperation {

    protected CouchbaseQueryOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeQuery(QueryRequest request, OperationResponse response) {
        Logger logger = response.getLogger();
        FilterData input = request.getFilter();
        Map<String, Object> operationProps = getContext().getOperationProperties();

        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Duration timeout = CouchbaseConnectorConfig.queryTimeout(operationProps, config);
        boolean adhoc = CouchbaseConnectorConfig.flag(operationProps, Constants.ADHOC, false);
        boolean readOnly = CouchbaseConnectorConfig.flag(operationProps, Constants.READONLY, false);
        String rawQuery = CouchbaseConnectorConfig.queryText(operationProps);

        Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();
        QueryFilter filter = input == null ? null : input.getFilter();
        Expression expression = filter == null ? null : filter.getExpression();

        if (rawQuery != null) {
            JsonObject params = JsonObject.create();
            bindParameters(expression, params);
            List<JsonObject> rows;
            try {
                rows = rows(cluster, rawQuery, params, adhoc, readOnly, timeout);
            } catch (RuntimeException e) {
                throw ConnectorError.isAuthenticationFailure(e) ? ConnectorError.authentication(e)
                        : new ConnectorException(sqlErrorMessage(e));
            }
            emit(input, response, rows, rows.isEmpty() ? "No rows returned" : null);
            return;
        }

        Keyspace keyspace = Keyspace.resolve(getContext().getObjectTypeId(), config);
        JsonObject params = JsonObject.create();
        String whereClause;
        try {
            whereClause = whereClause(expression, params);
        } catch (RuntimeException e) {
            throw ConnectorError.step("INVALID_FILTER", "Could not translate filter to SQL++: " + e.getMessage(), "filter");
        }
        String baseStatement = "SELECT keyspace_alias.*, META(keyspace_alias).id AS __documentKey "
                + "FROM " + keyspace.quoted() + " AS keyspace_alias"
                + (whereClause.isEmpty() ? "" : " WHERE " + whereClause);

        List<JsonObject> rows;
        try {
            rows = rows(cluster, baseStatement, params, adhoc, readOnly, timeout);
        } catch (RuntimeException e) {
            throw ConnectorError.isAuthenticationFailure(e) ? ConnectorError.authentication(e)
                        : new ConnectorException(sqlErrorMessage(e));
        }
        logger.fine("Executed SQL++: " + baseStatement + " params=" + params);
        emit(input, response, rows, rows.isEmpty() ? "No matching documents" : null);
    }

    private static List<JsonObject> rows(Cluster cluster, String statement, JsonObject params, boolean adhoc,
            boolean readOnly, Duration timeout) {
        QueryOptions options = QueryOptions.queryOptions()
                .parameters(params)
                .adhoc(adhoc)
                .readonly(readOnly)
                .timeout(timeout);
        List<JsonObject> rows = cluster.reactive().query(statement, options)
                .flatMapMany(ReactiveQueryResult::rowsAsObject)
                .collectList()
                .block(timeout.plusSeconds(5));
        return rows == null ? new ArrayList<JsonObject>() : rows;
    }

    /**
     * A short, readable message: the first error text Couchbase reports, such as
     * "syntax error - line 2, column 6, near 'FORM'". The full server response is left out of the process message.
     */
    static String sqlErrorMessage(RuntimeException e) {
        Matcher matcher = SQL_ERROR_TEXT.matcher(String.valueOf(e.getMessage()));
        return matcher.find() ? "SQL++ query failed: " + matcher.group(1) : "SQL++ query failed.";
    }

    private static final Pattern SQL_ERROR_TEXT = Pattern.compile("message\\\\?\"\\s*:\\s*\\\\?\"([^\"\\\\]+)");

    /**
     * Writes each row as one partial result. When there are no rows and a message is given, writes one document
     * {"count":0,"message":...} so a downstream step (such as Notify) has something to show for an empty result.
     */
    private static void emit(FilterData input, OperationResponse response, List<JsonObject> rows, String emptyMessage) {
        if (rows.isEmpty()) {
            if (emptyMessage != null) {
                byte[] bytes = JsonObject.create().put("count", 0).put("message", emptyMessage)
                        .toString().getBytes(StandardCharsets.UTF_8);
                response.addPartialResult(input, OperationStatus.SUCCESS, "NO_ROWS", emptyMessage,
                        PayloadUtil.toPayload(new ByteArrayInputStream(bytes)));
                response.finishPartialResult(input);
            }
            return;
        }
        for (JsonObject row : rows) {
            byte[] bytes = row.toString().getBytes(StandardCharsets.UTF_8);
            response.addPartialResult(input, OperationStatus.SUCCESS, "OK", null,
                    PayloadUtil.toPayload(new ByteArrayInputStream(bytes)));
        }
        response.finishPartialResult(input);
    }

    /** Each filter property becomes the value of the $name parameter with the same name. */
    private static void bindParameters(Expression expression, JsonObject params) {
        if (expression == null) {
            return;
        }
        if (expression instanceof GroupingExpression) {
            for (Expression nested : ((GroupingExpression) expression).getNestedExpressions()) {
                bindParameters(nested, params);
            }
        } else if (expression instanceof SimpleExpression) {
            SimpleExpression simple = (SimpleExpression) expression;
            List<String> arguments = simple.getArguments();
            if (arguments == null || arguments.isEmpty()) {
                throw ConnectorError.step("MISSING_FILTER_VALUE", "Filter on '" + simple.getProperty() + "' has no argument value", simple.getProperty());
            }
            params.put(simple.getProperty(), arguments.get(0));
        }
    }

    private String whereClause(Expression expression, JsonObject params) {
        if (expression == null) {
            return "";
        }
        return translate(expression, params, new AtomicLong());
    }

    private String translate(Expression expression, JsonObject params, AtomicLong counter) {
        if (expression instanceof GroupingExpression) {
            GroupingExpression grouping = (GroupingExpression) expression;
            String joiner = "OR".equalsIgnoreCase(String.valueOf(grouping.getOperator())) ? " OR " : " AND ";
            StringBuilder sb = new StringBuilder();
            List<Expression> nested = grouping.getNestedExpressions();
            for (int i = 0; i < nested.size(); i++) {
                if (i > 0) {
                    sb.append(joiner);
                }
                sb.append('(').append(translate(nested.get(i), params, counter)).append(')');
            }
            return sb.toString();
        }
        if (expression instanceof SimpleExpression) {
            SimpleExpression simple = (SimpleExpression) expression;
            String field = validatedFieldPath(simple.getProperty());
            String operator = mapOperator(String.valueOf(simple.getOperator()));
            List<String> arguments = simple.getArguments();
            if (arguments == null || arguments.isEmpty()) {
                throw new IllegalArgumentException("Filter on '" + field + "' has no argument value");
            }
            String paramName = "p" + counter.incrementAndGet();
            params.put(paramName, arguments.get(0));
            return "`" + field + "` " + operator + " $" + paramName;
        }
        throw new IllegalArgumentException("Unsupported filter expression type: " + expression.getClass());
    }

    /**
     * Only plain identifiers (optionally dot-separated for nested paths) may reach the SQL++ text.
     * The value is bound as a parameter, but the field name is spliced into the statement, so a
     * backtick or any other character in it would let the filter change the query.
     */
    private static String validatedFieldPath(String field) {
        if (field == null || !field.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")) {
            throw new IllegalArgumentException("Filter property '" + field
                    + "' is not a valid field name -- use letters, digits and underscores, dot-separated for nested paths");
        }
        return field;
    }

    private String mapOperator(String operator) {
        switch (operator) {
            case "EQUALS":
                return "=";
            case "NOT_EQUALS":
                return "!=";
            case "GREATER_THAN":
                return ">";
            case "GREATER_THAN_OR_EQUALS":
            case "GREATER_THAN_OR_EQUAL":
                return ">=";
            case "LESS_THAN":
                return "<";
            case "LESS_THAN_OR_EQUALS":
            case "LESS_THAN_OR_EQUAL":
                return "<=";
            case "LIKE":
                return "LIKE";
            default:
                throw new IllegalArgumentException("Unrecognised filter operator '" + operator
                        + "' -- extend CouchbaseQueryOperation.mapOperator() once confirmed against a live Atom");
        }
    }
}
