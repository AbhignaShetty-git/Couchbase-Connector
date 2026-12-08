/*
 * Boomi Data Process shape (Groovy 2.4) -- Try/Catch CATCH path.
 *
 * Never drop a failed document. Capture enough context that triage does not
 * require guessing: executionId is the join key back to Boomi Process Reporting.
 */
import com.boomi.execution.ExecutionUtil
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

def slurper = new JsonSlurper()
def now = new Date().format("yyyy-MM-dd'T'HH:mm:ss'Z'", TimeZone.getTimeZone('UTC'))

for (int i = 0; i < dataContext.getDataCount(); i++) {
    def is    = dataContext.getStream(i)
    def props = dataContext.getProperties(i)
    def text  = is.getText('UTF-8')

    def payload
    try { payload = slurper.parseText(text) } catch (Exception ignored) { payload = [ raw: text ] }

    def attempts = (props.getProperty('document.dynamic.userdefined.retryCount') ?: '0') as int

    def record = [
        key         : "dlq::${UUID.randomUUID()}".toString(),
        value       : [
            payload     : payload,
            error       : ExecutionUtil.getDynamicProcessProperty('DPP_LAST_ERROR')
                            ?: props.getProperty('document.dynamic.userdefined.errorMessage')
                            ?: 'unknown',
            attempts    : attempts,
            // ExecutionUtil has NO getProcessName() or getExecutionId(). Both
            // read naturally and neither exists -- javap on
            // container-execution.jar lists only getExecutionProperty,
            // getRuntimeExecutionProperty, getDynamicProcessProperty,
            // getContainerId, getAccountId and friends. Calling them throws
            // MissingMethodException, and a Data Process shape reports that as
            // the opaque "Error executing data process", so this script used to
            // destroy the very document it exists to preserve -- the failure
            // path failing is the worst possible place for a typo.
            //
            // These are execution PROPERTIES. A wrong key returns null instead
            // of throwing, which is the right failure mode for a DLQ writer.
            processName : ExecutionUtil.getExecutionProperty('PROCESS_NAME'),
            executionId : ExecutionUtil.getExecutionProperty('EXECUTION_ID'),
            containerId : ExecutionUtil.getContainerId(),
            failedAt    : now
        ]
    ]

    dataContext.storeStream(
        new ByteArrayInputStream(JsonOutput.toJson(record).getBytes('UTF-8')), props)
}
