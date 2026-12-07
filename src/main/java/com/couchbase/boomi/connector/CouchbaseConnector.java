package com.couchbase.boomi.connector;

import com.boomi.connector.api.BrowseContext;
import com.boomi.connector.api.Browser;
import com.boomi.connector.api.Operation;
import com.boomi.connector.api.OperationContext;
import com.boomi.connector.util.BaseConnector;

/**
 * Entry point named by {@code connectorClassName} in connector-config.xml.
 * Wires each Boomi operation "Action Type" (declared per-type in
 * connector-descriptor.xml) to its implementation. {@link BaseConnector}
 * throws {@code UnsupportedOperationException} for any {@code createXxx}
 * method left un-overridden, so only GET / QUERY / CREATE / UPDATE / UPSERT /
 * DELETE are exposed here -- Listen (CDC-by-polling on the Couchbase side) is out of
 * scope for this first pass; the platform already gets its CDC signal from
 * Postgres (see ../README.md's architecture diagram) and writes it to
 * Couchbase, which is the sink direction this connector implements.
 */
public class CouchbaseConnector extends BaseConnector {

    @Override
    public Browser createBrowser(BrowseContext context) {
        return new CouchbaseBrowser(context);
    }

    @Override
    public Operation createGetOperation(OperationContext context) {
        return new CouchbaseGetOperation(context);
    }

    @Override
    public Operation createQueryOperation(OperationContext context) {
        return new CouchbaseQueryOperation(context);
    }

    @Override
    public Operation createCreateOperation(OperationContext context) {
        return new CouchbaseCreateOperation(context);
    }

    @Override
    public Operation createUpdateOperation(OperationContext context) {
        return new CouchbaseUpdateOperation(context);
    }

    @Override
    public Operation createUpsertOperation(OperationContext context) {
        return new CouchbaseUpsertOperation(context);
    }

    @Override
    public Operation createDeleteOperation(OperationContext context) {
        return new CouchbaseDeleteOperation(context);
    }
}
