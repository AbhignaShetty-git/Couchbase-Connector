package com.yourcompany.couchbase;

import com.boomi.connector.api.GetRequest;
import com.boomi.connector.api.ObjectIdData;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.api.OperationResponse;
import com.boomi.connector.api.OperationStatus;
import com.boomi.connector.util.BaseGetOperation;
import com.couchbase.client.core.error.DocumentNotFoundException;
import com.couchbase.client.java.kv.GetResult;

/**
 * Retrieve: reads one document by key and returns its JSON. The key comes from the 'id' operation
 * property (or its dynamic document property). A missing document is an empty success (404).
 * KV Timeout limits how long the read may wait.
 */
public class RetrieveOperation extends BaseGetOperation {

    protected RetrieveOperation(OperationContext context) {
        super(context);
    }

    @Override
    protected void executeGet(GetRequest request, OperationResponse response) {
        ObjectIdData input = request.getObjectId();
        int kvTimeout = WriteOptions.kvTimeoutFrom(
                getContext().getOperationProperties().getProperty(WriteOptions.KV_TIMEOUT));
        try (CouchbaseConnection connection = new CouchbaseConnection(getContext(), kvTimeout)) {
            String key = CouchbaseConnection.operationKey(input, getContext());
            if (key == null) {
                response.addResult(input, OperationStatus.APPLICATION_ERROR, "400",
                        CouchbaseConnection.MISSING_KEY_MESSAGE,
                        CouchbaseConnection.errorPayload("400", "MissingDocumentKey",
                                CouchbaseConnection.MISSING_KEY_MESSAGE));
                return;
            }
            try {
                GetResult result = connection.collection().get(key);
                response.addResult(input, OperationStatus.SUCCESS, "200", "Document retrieved",
                        CouchbaseConnection.documentPayload(response, key, result.contentAsObject().toString()));
            } catch (DocumentNotFoundException e) {
                // A Get for an ID that doesn't exist is an empty success, not a failure (platform convention).
                response.addEmptyResult(input, OperationStatus.SUCCESS, "404", "Document not found");
            } catch (Exception e) {
                CouchbaseConnection.failDocument(response, input, e);
            }
        }
    }
}
