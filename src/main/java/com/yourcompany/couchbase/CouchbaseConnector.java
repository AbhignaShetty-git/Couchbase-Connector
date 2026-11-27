package com.yourcompany.couchbase;

import com.boomi.connector.api.BrowseContext;
import com.boomi.connector.api.Browser;
import com.boomi.connector.api.Operation;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.util.BaseConnector;

/**
 * Couchbase connector entry point. Holds no per-account state: each operation opens its own
 * {@link CouchbaseConnection} from the connection properties and closes it when done.
 */
public class CouchbaseConnector extends BaseConnector {

    @Override
    public Browser createBrowser(BrowseContext context) {
        return new CouchbaseBrowser(context);
    }

    @Override
    protected Operation createCreateOperation(OperationContext context) {
        return new CreateOperation(context);
    }

    @Override
    protected Operation createGetOperation(OperationContext context) {
        return new RetrieveOperation(context);
    }

    @Override
    protected Operation createUpdateOperation(OperationContext context) {
        return new UpdateOperation(context);
    }

    @Override
    protected Operation createDeleteOperation(OperationContext context) {
        return new DeleteOperation(context);
    }

    @Override
    protected Operation createUpsertOperation(OperationContext context) {
        return new UpsertOperation(context);
    }

    @Override
    protected Operation createQueryOperation(OperationContext context) {
        return new QueryOperation(context);
    }
}
