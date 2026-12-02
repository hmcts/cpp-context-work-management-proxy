package uk.gov.moj.cpp.workmanagement.proxy.api;

import static uk.gov.justice.services.messaging.JsonEnvelope.envelopeFrom;
import static uk.gov.justice.services.messaging.JsonObjects.createArrayBuilder;
import static uk.gov.justice.services.messaging.JsonObjects.createObjectBuilder;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.CASE_RESULTS_PROCESS_KEY;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.DELETION_REASON;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.LAST_UPDATED_BY_ID;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.LAST_UPDATED_BY_NAME;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.REMAND_ANCILLARY_DOCUMENTS_DELETION_REASON;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.SEND_DOCUMENTS_TO_PRISON_TASK_KEY;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.USERID_CAN_NOT_BE_NULL_EXCEPTION_MESSAGE;

import uk.gov.justice.services.adapter.rest.exception.BadRequestException;
import uk.gov.justice.services.core.annotation.CustomServiceComponent;
import uk.gov.justice.services.core.annotation.Handles;
import uk.gov.justice.services.messaging.JsonEnvelope;
import uk.gov.moj.cpp.workmanagement.proxy.api.service.UserService;

import java.util.List;

import javax.inject.Inject;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;

import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.task.Task;
import org.camunda.bpm.engine.task.TaskQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Removes existing automated "Remand ancillary documents - Send" tasks (task definition key
 * {@code Send_documents_to_prison} in the {@code case-results} process) in batches. Intended to be called
 * repeatedly by a Business Data Fix until {@code remaining} is 0.
 * <p>
 * The task runs in parallel with the DDJ removal branch of the case-results process, so the process instance is
 * NOT deleted. Instead the task is completed with a deletion reason, so the token flows on to the parallel join and
 * every other activity is untouched. businessprocesses' TasksCompletedListener records a task carrying a deletion
 * reason as deleted, so its viewstore and the work queues drop it.
 * <p>
 * Only the active (runtime) records are removed. Camunda history is kept: the historic task is ended and carries
 * the deletion reason and author, preserving the audit trail.
 * <p>
 * Manually created custom tasks (Send_documents_to_prison_custom_task_process) are not affected.
 */
@CustomServiceComponent("WorkManagement.Proxy.API")
public class DeleteRemandAncillaryDocumentsTasksApi {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeleteRemandAncillaryDocumentsTasksApi.class);

    static final int DEFAULT_BATCH_SIZE = 100;
    static final int MAX_BATCH_SIZE = 500;

    private static final String BATCH_SIZE = "batchSize";
    private static final String DRY_RUN = "dryRun";

    @Inject
    private TaskService taskService;

    @Inject
    private UserService userService;

    @Handles("delete-remand-ancillary-documents-tasks")
    public JsonEnvelope deleteRemandAncillaryDocumentsTasks(final JsonEnvelope envelope) {
        final String userId = envelope.metadata().userId().orElseThrow(() -> new IllegalArgumentException(USERID_CAN_NOT_BE_NULL_EXCEPTION_MESSAGE));
        final JsonObject payload = envelope.payloadAsJsonObject();
        final int batchSize = payload.getInt(BATCH_SIZE, DEFAULT_BATCH_SIZE);
        final boolean dryRun = payload.getBoolean(DRY_RUN, false);

        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new BadRequestException(String.format("batchSize must be between 1 and %d", MAX_BATCH_SIZE));
        }

        final List<Task> tasks = remandAncillaryDocumentsTasks().orderByTaskCreateTime().asc().listPage(0, batchSize);
        final JsonArrayBuilder taskIds = createArrayBuilder();
        tasks.forEach(task -> taskIds.add(task.getId()));

        if (dryRun) {
            final long remaining = remandAncillaryDocumentsTasks().count();
            LOGGER.info("[DRY-RUN] {} remand ancillary documents tasks would be deleted in this batch, {} in total", tasks.size(), remaining);
            return response(envelope, true, 0, taskIds, remaining);
        }

        final String userName = userNameFor(userId);
        tasks.forEach(task -> delete(task, userId, userName));

        final long remaining = remandAncillaryDocumentsTasks().count();
        LOGGER.info("Deleted {} remand ancillary documents tasks, {} remaining", tasks.size(), remaining);
        return response(envelope, false, tasks.size(), taskIds, remaining);
    }

    private void delete(final Task task, final String userId, final String userName) {
        final String taskId = task.getId();

        // businessprocesses TasksCompletedListener requires the author, and records the task as DELETED (not completed)
        // whenever a deletionReason is present
        taskService.setVariableLocal(taskId, LAST_UPDATED_BY_ID, userId);
        taskService.setVariableLocal(taskId, LAST_UPDATED_BY_NAME, userName);
        taskService.setVariableLocal(taskId, DELETION_REASON, REMAND_ANCILLARY_DOCUMENTS_DELETION_REASON);

        // completing (rather than deleting the process instance) lets the token flow on to the parallel join, so other
        // activities of the case-results process (e.g. DDJ removal) carry on and the process ends normally
        taskService.complete(taskId);

        LOGGER.info("Deleted remand ancillary documents task '{}' of process instance '{}'", taskId, task.getProcessInstanceId());
    }

    private TaskQuery remandAncillaryDocumentsTasks() {
        return taskService.createTaskQuery()
                .processDefinitionKey(CASE_RESULTS_PROCESS_KEY)
                .taskDefinitionKey(SEND_DOCUMENTS_TO_PRISON_TASK_KEY);
    }

    private String userNameFor(final String userId) {
        final String userDetails = userService.getUserDetails(userId);
        return userDetails != null ? userDetails : userId;
    }

    private static JsonEnvelope response(final JsonEnvelope envelope, final boolean dryRun, final int processed,
                                         final JsonArrayBuilder taskIds, final long remaining) {
        return envelopeFrom(envelope.metadata(), createObjectBuilder()
                .add(DRY_RUN, dryRun)
                .add("processed", processed)
                .add("taskIds", taskIds)
                .add("remaining", remaining)
                .build());
    }
}
