package com.yourcompany.couchbase;

import java.util.List;
import java.util.regex.Pattern;

import com.boomi.connector.api.FilterData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.QueryRequest;
import com.boomi.connector.util.BaseQueryOperation;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.query.QueryOptions;
import com.couchbase.client.java.query.QueryResult;

/**
 * Query: runs the SQL++ statement from the 'query' operation property and returns one JSON result
 * per row. Results are fetched a page at a time (LIMIT/OFFSET bound to 'pageSize'), so the full
 * result set is never held in memory. The statement runs read-only.
 *
 * <p>Filter and sort criteria built in Boomi's query builder are appended to the statement as WHERE
 * and ORDER BY clauses. Values are bound as parameters. If the statement already has a WHERE, GROUP
 * BY, or ORDER BY clause that would clash with the criteria, the operation fails with a clear error
 * rather than guessing where the clauses belong.
 */
public class QueryOperation extends BaseQueryOperation {

    static final String QUERY_PROPERTY = "query";
    static final String PAGE_SIZE_PROPERTY = "pageSize";
    static final long DEFAULT_PAGE_SIZE = 100L;
    static final long MAX_PAGE_SIZE = 10000L;

    private static final Pattern LIMIT_OR_OFFSET = Pattern.compile("\\b(LIMIT|OFFSET)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHERE = Pattern.compile("\\bWHERE\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern GROUP_BY = Pattern.compile("\\bGROUP\\s+BY\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORDER_BY = Pattern.compile("\\bORDER\\s+BY\\b", Pattern.CASE_INSENSITIVE);

    protected QueryOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeQuery(QueryRequest request, OperationResponse response) {
        FilterData input = request.getFilter();
        try (CouchbaseConnection connection = new CouchbaseConnection(getContext())) {
            try {
                runPagedQuery(connection, input, response);
            } catch (Exception e) {
                if (CouchbaseConnection.isServerLevel(e)) {
                    throw CouchbaseConnection.serverError(e);
                }
                response.addPartialResult(input, OperationStatus.APPLICATION_ERROR,
                        CouchbaseConnection.statusCodeFor(e), CouchbaseConnection.describe(e),
                        CouchbaseConnection.errorPayload(e));
            }
            response.finishPartialResult(input);
        }
    }

    private void runPagedQuery(CouchbaseConnection connection, FilterData input, OperationResponse response) {
        QueryFilterTranslator.Clauses clauses = QueryFilterTranslator.translate(input.getFilter());
        String statement = queryStatement(clauses);
        int pageSize = pageSize();
        String pagedStatement = statement + clauses.where + clauses.orderBy + " LIMIT $pageLimit OFFSET $pageOffset";

        long offset = 0;
        while (true) {
            JsonObject parameters = JsonObject.create();
            for (String name : clauses.parameters.getNames()) {
                parameters.put(name, clauses.parameters.get(name));
            }
            parameters.put("pageLimit", pageSize).put("pageOffset", offset);

            QueryResult result = connection.scope().query(pagedStatement,
                    QueryOptions.queryOptions().readonly(true).parameters(parameters));
            List<JsonObject> rows = result.rowsAsObject();
            for (JsonObject row : rows) {
                response.addPartialResult(input, OperationStatus.SUCCESS, "200", "Row returned",
                        CouchbaseConnection.jsonPayload(row.toString()));
            }
            if (rows.size() < pageSize) {
                return;
            }
            offset += rows.size();
        }
    }

    /**
     * Returns the configured statement without a trailing semicolon, or fails if it is unusable
     * with the criteria Boomi supplied.
     */
    private String queryStatement(QueryFilterTranslator.Clauses clauses) {
        String statement = getContext().getOperationProperties().getProperty(QUERY_PROPERTY);
        if (CouchbaseConnection.isBlank(statement)) {
            throw new IllegalArgumentException("Missing SQL++ statement: set the 'query' operation property");
        }
        String cleaned = statement.trim().replaceAll(";+\\s*$", "");
        if (LIMIT_OR_OFFSET.matcher(cleaned).find()) {
            throw new IllegalArgumentException(
                    "Remove LIMIT/OFFSET from the 'query' property: the connector pages results using 'pageSize'");
        }
        if (clauses.hasWhere() && WHERE.matcher(cleaned).find()) {
            throw new IllegalArgumentException(
                    "The 'query' property already has a WHERE clause. Remove it, or leave the filter empty");
        }
        if (clauses.hasWhere() && GROUP_BY.matcher(cleaned).find()) {
            throw new IllegalArgumentException(
                    "Filters cannot be added to a statement with GROUP BY. Remove the filter or the GROUP BY");
        }
        if (clauses.hasOrderBy() && ORDER_BY.matcher(cleaned).find()) {
            throw new IllegalArgumentException(
                    "The 'query' property already has an ORDER BY clause. Remove it, or leave the sort empty");
        }
        return cleaned;
    }

    private int pageSize() {
        long pageSize = getContext().getOperationProperties().getLongProperty(PAGE_SIZE_PROPERTY, DEFAULT_PAGE_SIZE);
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("'pageSize' must be between 1 and " + MAX_PAGE_SIZE);
        }
        return (int) pageSize;
    }
}
