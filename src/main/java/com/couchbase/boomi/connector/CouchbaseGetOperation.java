package com.couchbase.boomi.connector;

import com.boomi.connector.api.GetRequest;
import com.boomi.connector.api.ObjectIdData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.util.BaseGetOperation;
import com.boomi.connector.util.PayloadUtil;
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
 * Single-document KV get. The key is the Object ID entered for the step, and the document is fetched by that
 * exact key. Document ID Field is mandatory, as the spec requires.
 */
public class CouchbaseGetOperation extends BaseGetOperation {

    protected CouchbaseGetOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeGet(GetRequest request, OperationResponse response) {
        Map<String, Object> operationProps = getContext().getOperationProperties();
        CouchbaseConnectorConfig config = CouchbaseConnectorConfig.from(getContext());
        Duration timeout = CouchbaseConnectorConfig.kvTimeout(operationProps, config);

        Object configuredField = operationProps.get(Constants.DOCUMENT_ID_FIELD);
        String fieldName = configuredField == null ? null : String.valueOf(configuredField).trim();
        if (fieldName == null || fieldName.isEmpty()) {
            throw ConnectorError.step("MISSING_DOCUMENT_ID_FIELD",
                    "Document ID Field is mandatory: name the field in the stored JSON that holds the document key.",
                    "documentIdField");
        }

        Keyspace keyspace = Keyspace.forDocument(getContext().getObjectTypeId(), config,
                CouchbaseConnectorConfig.operationScope(operationProps),
                CouchbaseConnectorConfig.operationCollection(operationProps), request.getObjectId());
        Collection collection = CouchbaseClusterCache.getOrCreate(getContext(), config)
                .cluster()
                .bucket(keyspace.bucket())
                .scope(keyspace.scope())
                .collection(keyspace.collection());

        ObjectIdData idData = request.getObjectId();
        String documentKey = idData.getObjectId() == null ? null : idData.getObjectId().trim();
        if (documentKey == null || documentKey.isEmpty()) {
            reportError(response, idData, ConnectorError.document("MISSING_DOCUMENT_KEY",
                    DocumentKeys.MISSING_KEY_MESSAGE, "objectId"));
            return;
        }
        try {
            GetResult result = collection.get(documentKey, GetOptions.getOptions()
                    .timeout(timeout)
                    .retryStrategy(CouchbaseConnectorConfig.operationRetryStrategy(operationProps, config)));
            JsonObject body = result.contentAsObject();
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            response.addResult(idData, OperationStatus.SUCCESS, "OK", null,
                    PayloadUtil.toPayload(new ByteArrayInputStream(bytes)));
        } catch (DocumentNotFoundException e) {
            reportError(response, idData, ConnectorError.document("DOCUMENT_NOT_FOUND",
                    "No document with key " + documentKey, fieldName));
        } catch (RuntimeException e) {
            if (ConnectorError.isAuthenticationFailure(e)) {
                throw ConnectorError.authentication(e);
            }
            reportError(response, idData, ConnectorError.asDocumentFailure(e));
        }
    }

    private static void reportError(OperationResponse response, ObjectIdData idData,
            ConnectorError.DocumentFailure failure) {
        response.getLogger().warning(failure.getMessage());
        response.addEmptyResult(idData, OperationStatus.APPLICATION_ERROR, failure.code, failure.getMessage());
    }
}
