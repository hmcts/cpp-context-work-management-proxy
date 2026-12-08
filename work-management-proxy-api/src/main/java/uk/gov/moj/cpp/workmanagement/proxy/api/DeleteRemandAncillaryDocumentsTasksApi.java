package uk.gov.moj.cpp.workmanagement.proxy.api;

import static uk.gov.justice.services.messaging.JsonEnvelope.envelopeFrom;
import static uk.gov.justice.services.messaging.JsonObjects.createArrayBuilder;
import static uk.gov.justice.services.messaging.JsonObjects.createObjectBuilder;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.CASE_RESULTS_PROCESS_KEY;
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
 * Each task is deleted in a transaction of its own (see {@link RemandAncillaryDocumentsTaskDeleter}). A task that
 * cannot be deleted, e.g. because its delete listener throws, is skipped and logged: its changes roll back, the call
 * carries on with the tasks behind it, and the response lists it in {@code failedTasks}. It stays active, so it is
 * still counted in {@code remaining} and is tried again by the next call. At most {@value #MAX_FAILURES_PER_CALL}
 * failures are tried per call.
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
    static final int MAX_FAILURES_PER_CALL = 500;

    private static final String BATCH_SIZE = "batchSize";
    private static final String DRY_RUN = "dryRun";
    private static final String BUSINESS_KEY_PREFIX = "businessKeyPrefix";
    // also guards the LIKE pattern: no wildcards can get in
    private static final Pattern VALID_BUSINESS_KEY_PREFIX = Pattern.compile("[0-9a-f]{1,8}");

    @Inject
    private TaskService taskService;

    @Inject
    private RemandAncillaryDocumentsTaskDeleter taskDeleter;

    // a field (not the constant) so unit tests can lower it
    private int maxFailuresPerCall = MAX_FAILURES_PER_CALL;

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

        if (dryRun) {
            final List<Task> tasks = oldestFirst(remandAncillaryDocumentsTasks(businessKeyPrefix)).listPage(0, batchSize);
            final JsonArrayBuilder taskIds = createArrayBuilder();
            tasks.forEach(task -> taskIds.add(task.getId()));
            final long remaining = remandAncillaryDocumentsTasks(businessKeyPrefix).count();
            LOGGER.info("[DRY-RUN] {} remand ancillary documents tasks would be deleted in this batch, {} in total (businessKeyPrefix {})", tasks.size(), remaining, businessKeyPrefix);
            return response(envelope, true, 0, taskIds, createArrayBuilder(), 0, remaining, businessKeyPrefix);
        }

        final String userName = userNameFor(userId);
        final JsonArrayBuilder deletedTaskIds = createArrayBuilder();
        final JsonArrayBuilder failedTasks = createArrayBuilder();
        int deleted = 0;
        int failed = 0;

        // Deleted tasks drop out of the query, failed ones stay where they were. Tasks are taken oldest first, so the
        // failed ones of this call are always the first "failed" rows: skipping that many fills the batch with the
        // tasks behind them. At most maxFailuresPerCall failures are tried per call, so a long run of broken tasks
        // cannot keep the call going for ever.
        while (deleted < batchSize && failed < maxFailuresPerCall) {
            final List<Task> page = oldestFirst(remandAncillaryDocumentsTasks(businessKeyPrefix)).listPage(failed, batchSize - deleted);
            if (page.isEmpty()) {
                break;
            }
            for (final Task task : page) {
                try {
                    taskDeleter.delete(task, userId, userName);
                    deletedTaskIds.add(task.getId());
                    deleted++;
                } catch (final RuntimeException e) {
                    LOGGER.warn("Could not delete remand ancillary documents task '{}' of process instance '{}', skipping it", task.getId(), task.getProcessInstanceId(), e);
                    failedTasks.add(createObjectBuilder()
                            .add("taskId", task.getId())
                            .add("processInstanceId", task.getProcessInstanceId())
                            .add("error", describe(e)));
                    failed++;
                    if (failed >= maxFailuresPerCall) {
                        break;
                    }
                }
            }
        }

        final long remaining = remandAncillaryDocumentsTasks(businessKeyPrefix).count();
        LOGGER.info("Deleted {} remand ancillary documents tasks, {} failed, {} remaining (businessKeyPrefix {})", deleted, failed, remaining, businessKeyPrefix);
        return response(envelope, false, deleted, deletedTaskIds, failedTasks, failed, remaining, businessKeyPrefix);
    }

    private static TaskQuery oldestFirst(final TaskQuery query) {
        // task id as a tie-breaker keeps the order stable between queries for tasks created in the same millisecond
        return query.orderByTaskCreateTime().asc().orderByTaskId().asc();
    }

    private static String describe(final RuntimeException e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        final String message = root.getClass().getSimpleName() + ": " + root.getMessage();
        return message.length() > 500 ? message.substring(0, 500) : message;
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
                                         final JsonArrayBuilder taskIds, final JsonArrayBuilder failedTasks, final int failed,
                                         final long remaining, final String businessKeyPrefix) {
        final JsonObjectBuilder builder = createObjectBuilder()
                .add(DRY_RUN, dryRun)
                .add("processed", processed)
                .add("taskIds", taskIds)
                .add("failed", failed)
                .add("failedTasks", failedTasks)
                .add("remaining", remaining);
        if (businessKeyPrefix != null) {
            builder.add(BUSINESS_KEY_PREFIX, businessKeyPrefix);
        }
        return envelopeFrom(envelope.metadata(), builder.build());
    }
}
