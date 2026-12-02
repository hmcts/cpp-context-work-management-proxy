package uk.gov.moj.cpp.workmanagement.proxy.api;

import static javax.json.Json.createReader;
import static org.apache.http.HttpStatus.SC_BAD_REQUEST;
import static org.apache.http.HttpStatus.SC_OK;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static uk.gov.justice.services.messaging.JsonObjects.createObjectBuilder;

import uk.gov.moj.cpp.workmanagement.proxy.api.helper.AbstractIT;

import java.io.StringReader;

import javax.json.JsonObject;
import javax.ws.rs.core.Response;

import org.junit.jupiter.api.Test;

/**
 * Checks the endpoint wiring (routing, whitelist, access control, schema validation and response). The deletion
 * behaviour against the case-results process is covered by DeleteRemandAncillaryDocumentsTasksApiTest.
 */
public class DeleteRemandAncillaryDocumentsTasksIT extends AbstractIT {

    private static final String DELETE_REMAND_ANCILLARY_DOCUMENTS_TASKS = "/tasks/remand-ancillary-documents/delete";
    private static final String MEDIA_TYPE = "application/vnd.workmanagementproxy.delete-remand-ancillary-documents-tasks+json";

    @Test
    public void shouldReportRemandAncillaryDocumentsTasksOnDryRun() {
        final Response response = postCommand(getBaseUrl() + DELETE_REMAND_ANCILLARY_DOCUMENTS_TASKS, MEDIA_TYPE,
                createObjectBuilder().add("batchSize", 10).add("dryRun", true).build().toString());

        assertThat(response.getStatus(), is(SC_OK));
        final JsonObject payload = createReader(new StringReader(response.readEntity(String.class))).readObject();
        assertThat(payload.getBoolean("dryRun"), is(true));
        assertThat(payload.getInt("processed"), is(0));
        assertThat(payload.getInt("remaining"), greaterThanOrEqualTo(0));
        assertThat(payload.getJsonArray("taskIds").size(), is(Math.min(10, payload.getInt("remaining"))));
    }

    @Test
    public void shouldRejectBatchSizeOutsideAllowedRange() {
        final Response response = postCommand(getBaseUrl() + DELETE_REMAND_ANCILLARY_DOCUMENTS_TASKS, MEDIA_TYPE,
                createObjectBuilder().add("batchSize", 0).build().toString());

        assertThat(response.getStatus(), is(SC_BAD_REQUEST));
    }
}
