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
import java.util.regex.Pattern;

import javax.inject.Inject;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;

import org.camunda.bpm.engine.HistoryService;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.task.Task;
import org.camunda.bpm.engine.task.TaskQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes the {@code case-results} process instances that have an active automated "Remand ancillary documents -
 * Send" task (task definition key {@code Send_documents_to_prison}), together with all their Camunda history, in
 * batches. Intended to be called repeatedly by a Business Data Fix until {@code remaining} is 0.
 * <p>
 * Neither branch of such a process is kept: the remand task is removed and the pending "Remove DDJ from hearing"
 * step (usually waiting on its 28 day timer) never runs. Camunda refuses to delete a task that belongs to a running
 * process, so the whole process instance is deleted instead. Deleting it fires the task's "delete" listeners;
 * businessprocesses' TasksCompletedListener records a task carrying a deletion reason as deleted, so its viewstore and
 * the work queues drop it. The process instance's history (activities, tasks, variables, details, comments, jobs and
 * incidents) is then deleted.
 * <p>
 * Parallel runs: give each run a different {@code businessKeyPrefix} (lowercase hex, e.g. "0" to "f"). A run only
 * sees processes whose business key (a UUID built from hearing id and case id) starts with its prefix, and reports
 * {@code remaining} for that prefix only, so runs with non-overlapping prefixes never touch each other's tasks. A run
 * without a prefix sees every task, so it must not run alongside prefixed runs.
 * <p>
 * case-results instances without a remand task (no custodial result) and manually created custom tasks
 * (Send_documents_to_prison_custom_task_process) are not affected.
 */
@CustomServiceComponent("WorkManagement.Proxy.API")
public class DeleteRemandAncillaryDocumentsTasksApi {

    private static final Logger LOGGER = LoggerFactory.getLogger(DeleteRemandAncillaryDocumentsTasksApi.class);

    static final int DEFAULT_BATCH_SIZE = 100;
    static final int MAX_BATCH_SIZE = 500;

    private static final String BATCH_SIZE = "batchSize";
    private static final String DRY_RUN = "dryRun";
    private static final String BUSINESS_KEY_PREFIX = "businessKeyPrefix";
    // also guards the LIKE pattern: no wildcards can get in
    private static final Pattern VALID_BUSINESS_KEY_PREFIX = Pattern.compile("[0-9a-f]{1,8}");

    @Inject
    private TaskService taskService;

    @Inject
    private RuntimeService runtimeService;

    @Inject
    private HistoryService historyService;

    @Inject
    private UserService userService;

    @Handles("delete-remand-ancillary-documents-tasks")
    public JsonEnvelope deleteRemandAncillaryDocumentsTasks(final JsonEnvelope envelope) {
        final String userId = envelope.metadata().userId().orElseThrow(() -> new IllegalArgumentException(USERID_CAN_NOT_BE_NULL_EXCEPTION_MESSAGE));
        final JsonObject payload = envelope.payloadAsJsonObject();
        final int batchSize = payload.getInt(BATCH_SIZE, DEFAULT_BATCH_SIZE);
        final boolean dryRun = payload.getBoolean(DRY_RUN, false);

        final String businessKeyPrefix = payload.getString(BUSINESS_KEY_PREFIX, null);

        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new BadRequestException(String.format("batchSize must be between 1 and %d", MAX_BATCH_SIZE));
        }
        if (businessKeyPrefix != null && !VALID_BUSINESS_KEY_PREFIX.matcher(businessKeyPrefix).matches()) {
            throw new BadRequestException("businessKeyPrefix must be 1 to 8 lowercase hex characters");
        }

        final List<Task> tasks = remandAncillaryDocumentsTasks(businessKeyPrefix).orderByTaskCreateTime().asc().listPage(0, batchSize);
        final JsonArrayBuilder taskIds = createArrayBuilder();
        tasks.forEach(task -> taskIds.add(task.getId()));

        if (dryRun) {
            final long remaining = remandAncillaryDocumentsTasks(businessKeyPrefix).count();
            LOGGER.info("[DRY-RUN] {} remand ancillary documents tasks would be deleted in this batch, {} in total (businessKeyPrefix {})", tasks.size(), remaining, businessKeyPrefix);
            return response(envelope, true, 0, taskIds, remaining, businessKeyPrefix);
        }

        final String userName = userNameFor(userId);
        tasks.forEach(task -> delete(task, userId, userName));

        final long remaining = remandAncillaryDocumentsTasks(businessKeyPrefix).count();
        LOGGER.info("Deleted {} remand ancillary documents tasks, {} remaining (businessKeyPrefix {})", tasks.size(), remaining, businessKeyPrefix);
        return response(envelope, false, tasks.size(), taskIds, remaining, businessKeyPrefix);
    }

    private void delete(final Task task, final String userId, final String userName) {
        final String taskId = task.getId();
        final String processInstanceId = task.getProcessInstanceId();

        // businessprocesses TasksCompletedListener (also bound to the task's "delete" event) requires the author, and
        // records the task as DELETED (not completed) whenever a deletionReason is present
        taskService.setVariableLocal(taskId, LAST_UPDATED_BY_ID, userId);
        taskService.setVariableLocal(taskId, LAST_UPDATED_BY_NAME, userName);
        taskService.setVariableLocal(taskId, DELETION_REASON, REMAND_ANCILLARY_DOCUMENTS_DELETION_REASON);

        // custom listeners are NOT skipped so the task's delete listener updates the businessprocesses viewstore
        runtimeService.deleteProcessInstance(processInstanceId, REMAND_ANCILLARY_DOCUMENTS_DELETION_REASON, false, true, false);
        historyService.deleteHistoricProcessInstance(processInstanceId);

        LOGGER.info("Deleted case-results process instance '{}' with its remand ancillary documents task '{}' and history", processInstanceId, taskId);
    }

    private TaskQuery remandAncillaryDocumentsTasks(final String businessKeyPrefix) {
        final TaskQuery query = taskService.createTaskQuery()
                .processDefinitionKey(CASE_RESULTS_PROCESS_KEY)
                .taskDefinitionKey(SEND_DOCUMENTS_TO_PRISON_TASK_KEY);
        return businessKeyPrefix == null ? query : query.processInstanceBusinessKeyLike(businessKeyPrefix + "%");
    }

    private String userNameFor(final String userId) {
        final String userDetails = userService.getUserDetails(userId);
        return userDetails != null ? userDetails : userId;
    }

    private static JsonEnvelope response(final JsonEnvelope envelope, final boolean dryRun, final int processed,
                                         final JsonArrayBuilder taskIds, final long remaining, final String businessKeyPrefix) {
        final JsonObjectBuilder builder = createObjectBuilder()
                .add(DRY_RUN, dryRun)
                .add("processed", processed)
                .add("taskIds", taskIds)
                .add("remaining", remaining);
        if (businessKeyPrefix != null) {
            builder.add(BUSINESS_KEY_PREFIX, businessKeyPrefix);
        }
        return envelopeFrom(envelope.metadata(), builder.build());
    }
}
