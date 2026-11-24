/*
 * Boomi Data Process shape -> Custom Scripting -> Groovy 2.4
 *
 * MANDATORY immediately after every Couchbase Query Service call.
 *
 * WHY: the Query Service returns HTTP 200 even when the statement FAILS --
 * the error lives in the response body:
 *     { "status": "fatal", "errors": [ { "code": 3000, "msg": "..." } ] }
 * Boomi's HTTP Client connector sees 200 and reports success, your Try/Catch
 * never fires, your watermark advances, and you silently lose the batch.
 *
 * Throwing here routes the document down the Try/Catch failure path.
 */
import groovy.json.JsonSlurper

def slurper = new JsonSlurper()

for (int i = 0; i < dataContext.getDataCount(); i++) {
    def is    = dataContext.getStream(i)
    def props = dataContext.getProperties(i)
    def text  = is.getText('UTF-8')

    def resp
    try {
        resp = slurper.parseText(text)
    } catch (Exception e) {
        throw new Exception("Couchbase returned a non-JSON body: ${text.take(500)}")
    }

    if (resp.status != 'success') {
        throw new Exception("Couchbase query failed: status=${resp.status} errors=${resp.errors}")
    }
    if (resp.errors && resp.errors.size() > 0) {
        throw new Exception("Couchbase query reported errors: ${resp.errors}")
    }

    def mutations = resp.metrics?.mutationCount ?: 0
    props.setProperty('document.dynamic.userdefined.mutationCount', mutations.toString())

    dataContext.storeStream(new ByteArrayInputStream(text.getBytes('UTF-8')), props)
}
