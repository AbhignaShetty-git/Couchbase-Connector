/*
 * Boomi Data Process shape -> Custom Scripting -> Groovy 2.4
 *
 * Collapses N incoming documents into ONE parameterized SQL++ UPSERT request.
 * Place AFTER a Flow Control shape with batch size 100-500.
 *
 * Input  (one per document): { "key": "...", "value": { ... } }
 * Output (one document)    : a Couchbase Query Service request body
 *
 * Sets dynamic process properties:
 *   BATCH_MAX_LSN  - highest _meta.lsn in the batch; the downstream Set Properties
 *                    shape writes this to the persisted CDC_Watermark, but ONLY
 *                    after Couchbase confirms success.
 *   BATCH_SIZE     - document count, for logging/metrics.
 */
import com.boomi.execution.ExecutionUtil
import groovy.json.JsonSlurper
import groovy.json.JsonOutput

def slurper      = new JsonSlurper()
def batch        = []
long maxWatermark = 0L

def KEYSPACE = '`app`.`sales`.`orders`'

for (int i = 0; i < dataContext.getDataCount(); i++) {
    def is  = dataContext.getStream(i)
    def doc = slurper.parse(is)

    if (doc?.key == null || doc?.value == null) {
        throw new Exception("Malformed document at index ${i}: expected {key, value}")
    }

    batch << [ k: doc.key, v: doc.value ]

    long lsn = (doc.value?._meta?.lsn ?: 0L) as long
    if (lsn > maxWatermark) { maxWatermark = lsn }
}

// NOTE the escaped \$batch. Unescaped, Groovy would interpolate it as a variable
// and you would ship a statement referencing an empty string. This is THE bug
// people hit in this script.
def statement = "UPSERT INTO ${KEYSPACE} (KEY k, VALUE v) SELECT d.k, d.v FROM \$batch AS d"

// Parameterized, not string-concatenated: no injection surface, and Couchbase
// reuses the cached query plan because the statement text never changes.
def body = [ statement: statement, '$batch': batch ]

ExecutionUtil.setDynamicProcessProperty('BATCH_MAX_LSN', maxWatermark.toString(), false)
ExecutionUtil.setDynamicProcessProperty('BATCH_SIZE',    batch.size().toString(),  false)

def props = new Properties()
props.setProperty('document.dynamic.userdefined.batchSize', batch.size().toString())

dataContext.storeStream(
    new ByteArrayInputStream(JsonOutput.toJson(body).getBytes('UTF-8')), props)
