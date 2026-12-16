package com.couchbase.boomi.connector;

import com.boomi.connector.api.GetRequest;
import com.boomi.connector.api.ObjectIdData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.api.PayloadUtil;
import com.boomi.connector.util.BaseGetOperation;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.java.Collection;
import com.couchbase.client.java.json.JsonObject;
import com.couchbase.client.java.kv.GetOptions;
import com.couchbase.client.java.kv.GetResult;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * Single-document KV get, addressed by document key. This is the "Get"
 * shape counterpart to {@link CouchbaseUpsertOperation}: give it a document
 * id and it returns that one JSON document, or an APPLICATION_ERROR if the
 * key does not exist.
 *
 * <p>For bulk retrieval by predicate (as opposed to a single known key), use
 * the Query operation ({@link CouchbaseQueryOperation}) instead.
 */
public class CouchbaseGetOperation extends BaseGetOperation {

    protected CouchbaseGetOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeGet(GetRequest request, OperationResponse response) {
        Map<String, Object> operationProps = getContext().getOperationProperties();
        Duration timeout = CouchbaseConnectorConfig.kvTimeout(operationProps);

        ObjectIdData idData = request.getObjectId();
        Keyspace keyspace = Keyspace.resolve(getContext().getObjectTypeId(), idData);
        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Collection collection = CouchbaseClusterCache.getOrCreate(getContext(), config)
                .cluster()
                .bucket(keyspace.bucket())
                .scope(keyspace.scope())
                .collection(keyspace.collection());


        String documentKey = idData.getObjectId();
        try {
            GetResult result = collection.get(documentKey, GetOptions.getOptions().timeout(timeout));
            JsonObject body = result.contentAsObject();
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            response.addResult(idData, OperationStatus.SUCCESS, "OK", null,
                    PayloadUtil.toPayload(new ByteArrayInputStream(bytes)));
        } catch (DocumentNotFoundException e) {
            response.addEmptyResult(idData, OperationStatus.APPLICATION_ERROR, "404", "Document not found: " + documentKey);
        } catch (RuntimeException e) {
            response.getLogger().warning("Get failed for document " + documentKey + ": " + e);
            response.addEmptyResult(idData, OperationStatus.APPLICATION_ERROR, e.getClass().getSimpleName(), String.valueOf(e.getMessage()));
        }
    }
}
