package com.yourcompany.couchbase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.boomi.connector.api.ConnectorException;

public class CouchbaseBrowserTest {

    @Test
    public void blankSampleIsAllowed() {
        assertNull(CouchbaseBrowser.validateSampleJson(null));
        assertNull(CouchbaseBrowser.validateSampleJson(""));
        assertNull(CouchbaseBrowser.validateSampleJson("   "));
    }

    @Test
    public void validJsonObjectIsParsed() {
        String sample = "{\"id\": 0, \"type\": \"\", \"name\": \"\"}";
        assertEquals("", CouchbaseBrowser.validateSampleJson(sample).getString("type"));
    }

    @Test
    public void malformedJsonIsRejected() {
        assertRejected("{\"id\": 0, \"name\": }");
    }

    @Test
    public void jsonArrayIsRejected() {
        assertRejected("[{\"id\": 0}]");
    }

    @Test
    public void plainTextIsRejected() {
        assertRejected("airline");
    }

    private static void assertRejected(String text) {
        try {
            CouchbaseBrowser.validateSampleJson(text);
            fail("expected ConnectorException for: " + text);
        } catch (ConnectorException e) {
            assertTrue(e.getMessage().contains("Target Document Structure"));
        }
    }
}
