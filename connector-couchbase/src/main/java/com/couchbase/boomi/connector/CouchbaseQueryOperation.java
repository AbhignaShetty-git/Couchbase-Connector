package com.couchbase.boomi.connector;

import com.boomi.connector.api.ConnectorException;
import com.boomi.connector.api.Expression;
import com.boomi.connector.api.FilterData;
import com.boomi.connector.api.GroupingExpression;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.PayloadUtil;
import com.boomi.connector.api.QueryFilter;
import com.boomi.connector.api.QueryRequest;
import com.boomi.connector.api.SimpleExpression;
import com.boomi.connector.util.BaseQueryOperation;
import com.couchbase.client.java.Cluster;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.query.QueryOptions;
import com.couchbase.client.java.query.QueryScanConsistency;
import com.couchbase.client.java.query.ReactiveQueryResult;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Parameterized SQL++ query, replacing the hand-built N1QL-over-HTTP path
 * used by the platform this connector was extracted from (a "CB-SQLPP-
 * Execute" HTTP operation, and an assertQuerySuccess.groovy step that
 * exists only because that path returns HTTP 200 on a failed statement).
 *
 * <p>Translates Boomi's {@link QueryFilter} expression tree into a single
 * parameterized WHERE clause -- never string-concatenated -- per the
 * research doc's "Parameterized SQL++ best practices" note, and runs with
 * {@code adhoc(false)} so the server caches the plan across the bounded set
 * of query shapes this connector actually produces (one per filtered
 * field-combination), instead of re-planning every execution.
 *
 * <p>Filter operator tokens (EQUALS, GREATER_THAN, ...) are read off
 * {@link SimpleExpression#getOperator()} as a String, matching the pattern
 * shown in Boomi's own "Implementing the Query operation" doc page; the
 * exact canonical set of operator ids Boomi sends is a platform-wide
 * constant this code has not been checked against a live Atom, so
 * {@link #mapOperator} intentionally throws on anything it does not
 * recognise rather than silently mis-filtering.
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

        QueryScanConsistency scanConsistency = CouchbaseConnectorConfig.scanConsistency(operationProps);
        Duration timeout = CouchbaseConnectorConfig.queryTimeout(operationProps);

        Keyspace keyspace = Keyspace.parse(getContext().getObjectTypeId());
        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Cluster cluster = CouchbaseClusterCache.getOrCreate(getContext(), config).cluster();

        QueryFilter filter = input == null ? null : input.getFilter();
        Expression expression = filter == null ? null : filter.getExpression();

        JsonObject params = JsonObject.create();
        String whereClause;
        try {
            whereClause = whereClause(expression, params);
        } catch (RuntimeException e) {
            throw new ConnectorException("Could not translate filter to SQL++: " + e.getMessage(), e);
        }

        String statement = "SELECT keyspace_alias.*, META(keyspace_alias).id AS __documentKey "
                + "FROM " + keyspace.quoted() + " AS keyspace_alias"
                + (whereClause.isEmpty() ? "" : " WHERE " + whereClause);

        logger.fine("Executing SQL++: " + statement + " params=" + params);

        QueryOptions options = QueryOptions.queryOptions()
                .parameters(params)
                .adhoc(false)
                .scanConsistency(scanConsistency)
                .timeout(timeout);

        AtomicLong rowCount = new AtomicLong();
        cluster.reactive().query(statement, options)
                .flatMapMany(ReactiveQueryResult::rowsAsObject)
                .doOnNext(row -> {
                    rowCount.incrementAndGet();
                    byte[] bytes = row.toString().getBytes(StandardCharsets.UTF_8);
                    response.addPartialResult(input, OperationStatus.SUCCESS, "OK", null,
                            PayloadUtil.toPayload(new ByteArrayInputStream(bytes)));
                })
                .blockLast(timeout.plusSeconds(5));

        if (rowCount.get() > 0) {
            response.finishPartialResult(input);
        } else {
            response.addEmptyResult(input, OperationStatus.SUCCESS, "OK", "No matching documents");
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
