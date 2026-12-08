package uk.gov.moj.cpp.workmanagement.proxy.api;

import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.DELETION_REASON;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.LAST_UPDATED_BY_ID;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.LAST_UPDATED_BY_NAME;
import static uk.gov.moj.cpp.workmanagement.proxy.api.util.ContextConstants.REMAND_ANCILLARY_DOCUMENTS_DELETION_REASON;

import javax.inject.Inject;
import javax.transaction.Transactional;
import javax.transaction.Transactional.TxType;

import org.camunda.bpm.engine.HistoryService;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.task.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes one "Remand ancillary documents - Send" task's case-results process instance and its history, in a
 * transaction of its own. A separate bean, so that the transaction interceptor applies: if this task fails (e.g. its
 * delete listener throws), only its own changes roll back and the rest of the batch is unaffected.
 */
public class RemandAncillaryDocumentsTaskDeleter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RemandAncillaryDocumentsTaskDeleter.class);

    @Inject
    private TaskService taskService;

    @Inject
    private RuntimeService runtimeService;

    @Inject
    private HistoryService historyService;

    @Transactional(TxType.REQUIRES_NEW)
    public void delete(final Task task, final String userId, final String userName) {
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
}
