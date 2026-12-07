package uk.gov.moj.cpp.workmanagement.proxy.api;

import static java.util.UUID.randomUUID;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;
import static uk.gov.justice.services.messaging.Envelope.metadataBuilder;
import static uk.gov.justice.services.messaging.JsonEnvelope.envelopeFrom;
import static uk.gov.justice.services.messaging.JsonObjects.createObjectBuilder;
import static uk.gov.justice.services.test.utils.core.reflection.ReflectionUtil.setField;

import uk.gov.justice.services.adapter.rest.exception.BadRequestException;
import uk.gov.justice.services.messaging.JsonEnvelope;
import uk.gov.moj.cpp.workmanagement.proxy.api.service.UserService;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import javax.json.JsonString;

import com.google.common.collect.ImmutableMap;
import org.camunda.bpm.engine.HistoryService;
import org.camunda.bpm.engine.ManagementService;
import org.camunda.bpm.engine.RuntimeService;
import org.camunda.bpm.engine.TaskService;
import org.camunda.bpm.engine.runtime.ProcessInstance;
import org.camunda.bpm.engine.impl.util.ClockUtil;
import org.camunda.bpm.engine.task.Task;
import org.camunda.bpm.engine.test.Deployment;
import org.camunda.bpm.extension.junit5.test.ProcessEngineExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith({MockitoExtension.class, ProcessEngineExtension.class})
@MockitoSettings(strictness = Strictness.LENIENT)
@Deployment(resources = {"case-results-test-process.bpmn", "send-documents-to-prison-custom-test-process.bpmn", "sample-test-process.bpmn"})
public class DeleteRemandAncillaryDocumentsTasksApiTest {

    private static final String CASE_RESULTS = "case-results";
    private static final String SEND_DOCUMENTS_TO_PRISON = "Send_documents_to_prison";
    private static final String CUSTOM_PROCESS = "Send_documents_to_prison_custom_task_process";
    private static final String ACTION = "delete-remand-ancillary-documents-tasks";
    private static final UUID USER_ID = randomUUID();
    private static final String USER_NAME = "System User";

    @RegisterExtension
    ProcessEngineExtension extension = ProcessEngineExtension.builder()
            .configurationResource("camunda.cfg.xml")
            .build();

    @Mock
    private UserService userService;

    private final DeleteRemandAncillaryDocumentsTasksApi api = new DeleteRemandAncillaryDocumentsTasksApi();

    private TaskService taskService;
    private RuntimeService runtimeService;
    private HistoryService historyService;
    private ManagementService managementService;

    @BeforeEach
    public void setUp() {
        taskService = extension.getProcessEngine().getTaskService();
        runtimeService = extension.getProcessEngine().getRuntimeService();
        historyService = extension.getProcessEngine().getHistoryService();
        managementService = extension.getProcessEngine().getManagementService();
        final RemandAncillaryDocumentsTaskDeleter taskDeleter = new RemandAncillaryDocumentsTaskDeleter();
        setField(taskDeleter, "taskService", taskService);
        setField(taskDeleter, "runtimeService", runtimeService);
        setField(taskDeleter, "historyService", historyService);
        setField(api, "taskService", taskService);
        setField(api, "taskDeleter", taskDeleter);
        setField(api, "userService", userService);
        when(userService.getUserDetails(USER_ID.toString())).thenReturn(USER_NAME);
        RecordingTaskEndListener.reset();
    }

    @AfterEach
    public void tearDown() {
        ClockUtil.reset();
    }

    @Test
    public void shouldDeleteMagistratesProcessIncludingPendingDdjRemovalAndHistory() {
        final ProcessInstance processInstance = startCaseResults("MAGISTRATES", true);
        final String processInstanceId = processInstance.getId();
        final String taskId = remandTaskIdFor(processInstance);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(10, false)).payloadAsJsonObject();

        assertThat(response.getBoolean("dryRun"), is(false));
        assertThat(response.getInt("processed"), is(1));
        assertThat(response.getInt("remaining"), is(0));
        assertThat(taskIds(response), containsInAnyOrder(taskId));

        // runtime: task, process instance and its 28 day DDJ removal timer are gone
        assertThat(taskService.createTaskQuery().taskId(taskId).count(), is(0L));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(processInstanceId).count(), is(0L));
        assertThat(managementService.createJobQuery().processInstanceId(processInstanceId).count(), is(0L));
        assertNoHistoryLeftFor(processInstanceId, taskId);
    }

    @Test
    public void shouldDeleteCrownProcessAndHistory() {
        final ProcessInstance processInstance = startCaseResults("CROWN", true);
        final String taskId = remandTaskIdFor(processInstance);

        api.deleteRemandAncillaryDocumentsTasks(envelope(10, false));

        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(processInstance.getId()).count(), is(0L));
        assertNoHistoryLeftFor(processInstance.getId(), taskId);
    }

    @Test
    public void shouldSetAuthorAndDeletionReasonBeforeTaskIsDeleted() {
        final ProcessInstance processInstance = startCaseResults("MAGISTRATES", true);
        final String taskId = remandTaskIdFor(processInstance);

        api.deleteRemandAncillaryDocumentsTasks(envelope(10, false));

        final List<Map<String, Object>> deleted = RecordingTaskEndListener.endedTaskVariables();
        assertThat(deleted, hasSize(1));
        assertThat(deleted.get(0).get("taskId"), is(taskId));
        assertThat(deleted.get(0).get("eventName"), is("delete"));
        assertThat(deleted.get(0).get("lastUpdatedByID"), is(USER_ID.toString()));
        assertThat(deleted.get(0).get("lastUpdatedByName"), is(USER_NAME));
        assertThat(deleted.get(0).get("deletionReason"), is(notNullValue()));
    }

    @Test
    public void shouldOnlyProcessUpToBatchSizeAndReportRemaining() {
        startCaseResults("MAGISTRATES", true);
        startCaseResults("MAGISTRATES", true);
        startCaseResults("CROWN", true);

        final JsonObject first = api.deleteRemandAncillaryDocumentsTasks(envelope(2, false)).payloadAsJsonObject();
        assertThat(first.getInt("processed"), is(2));
        assertThat(first.getInt("remaining"), is(1));
        assertThat(remandTaskCount(), is(1L));

        final JsonObject second = api.deleteRemandAncillaryDocumentsTasks(envelope(2, false)).payloadAsJsonObject();
        assertThat(second.getInt("processed"), is(1));
        assertThat(second.getInt("remaining"), is(0));
        assertThat(remandTaskCount(), is(0L));
    }

    @Test
    public void shouldNotChangeAnythingOnDryRun() {
        final ProcessInstance processInstance = startCaseResults("MAGISTRATES", true);
        final String taskId = remandTaskIdFor(processInstance);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(10, true)).payloadAsJsonObject();

        assertThat(response.getBoolean("dryRun"), is(true));
        assertThat(response.getInt("processed"), is(0));
        assertThat(response.getInt("remaining"), is(1));
        assertThat(taskIds(response), containsInAnyOrder(taskId));
        assertThat(taskService.createTaskQuery().taskId(taskId).count(), is(1L));
        assertThat(RecordingTaskEndListener.endedTaskVariables(), is(empty()));
    }

    @Test
    public void shouldNotTouchCustomOrOtherTasks() {
        final String customTaskId = taskService.createTaskQuery()
                .processInstanceId(runtimeService.startProcessInstanceByKey(CUSTOM_PROCESS).getId()).singleResult().getId();
        final ProcessInstance otherProcess = runtimeService.startProcessInstanceByKey("sample_test_custom_task_process", randomUUID().toString());
        final long otherTasksBefore = taskService.createTaskQuery().processInstanceId(otherProcess.getId()).count();
        final ProcessInstance noCustodialResults = startCaseResults("MAGISTRATES", false);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(10, false)).payloadAsJsonObject();

        assertThat(response.getInt("processed"), is(0));
        assertThat(response.getInt("remaining"), is(0));
        assertThat(taskService.createTaskQuery().taskId(customTaskId).count(), is(1L));
        assertThat(taskService.createTaskQuery().processInstanceId(otherProcess.getId()).count(), is(otherTasksBefore));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(noCustodialResults.getId()).count(), is(1L));
        assertThat(managementService.createJobQuery().processInstanceId(noCustodialResults.getId()).timers().count(), is(1L));
    }

    @Test
    public void shouldDefaultBatchSizeWhenNotProvided() {
        startCaseResults("MAGISTRATES", true);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(createObjectBuilder())).payloadAsJsonObject();

        assertThat(response.getInt("processed"), is(1));
        assertThat(response.getBoolean("dryRun"), is(false));
    }

    @Test
    public void shouldOnlyProcessTasksWhoseBusinessKeyStartsWithPrefix() {
        final ProcessInstance a1 = startCaseResults("a1" + randomUUID().toString().substring(2), "MAGISTRATES");
        final ProcessInstance a2 = startCaseResults("a2" + randomUUID().toString().substring(2), "CROWN");
        final ProcessInstance b1 = startCaseResults("b1" + randomUUID().toString().substring(2), "MAGISTRATES");
        final String a1TaskId = remandTaskIdFor(a1);
        final String a2TaskId = remandTaskIdFor(a2);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(prefixed(10, false, "a"))).payloadAsJsonObject();

        assertThat(response.getString("businessKeyPrefix"), is("a"));
        assertThat(response.getInt("processed"), is(2));
        assertThat(response.getInt("remaining"), is(0));
        assertThat(taskIds(response), containsInAnyOrder(a1TaskId, a2TaskId));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(a1.getId()).count(), is(0L));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(a2.getId()).count(), is(0L));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(b1.getId()).count(), is(1L));
        assertThat(remandTaskCount(), is(1L));
    }

    @Test
    public void shouldSplitTasksBetweenPrefixesWithoutOverlap() {
        for (int i = 0; i < 40; i++) {
            startCaseResults("MAGISTRATES", true);
        }

        final List<String> seen = new ArrayList<>();
        long remainingSum = 0;
        for (final char prefix : "0123456789abcdef".toCharArray()) {
            final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(prefixed(500, true, String.valueOf(prefix)))).payloadAsJsonObject();
            seen.addAll(taskIds(response));
            remainingSum += response.getInt("remaining");
        }

        assertThat(seen, hasSize(40));
        assertThat(new HashSet<>(seen), hasSize(40));
        assertThat(remainingSum, is(40L));
    }

    @Test
    public void shouldRejectInvalidBusinessKeyPrefix() {
        assertThrows(BadRequestException.class, () -> api.deleteRemandAncillaryDocumentsTasks(envelope(prefixed(10, false, ""))));
        assertThrows(BadRequestException.class, () -> api.deleteRemandAncillaryDocumentsTasks(envelope(prefixed(10, false, "%"))));
        assertThrows(BadRequestException.class, () -> api.deleteRemandAncillaryDocumentsTasks(envelope(prefixed(10, false, "A"))));
        assertThrows(BadRequestException.class, () -> api.deleteRemandAncillaryDocumentsTasks(envelope(prefixed(10, false, "g"))));
    }

    @Test
    public void shouldNotReportPrefixWhenNotGiven() {
        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(10, true)).payloadAsJsonObject();

        assertThat(response.containsKey("businessKeyPrefix"), is(false));
    }

    @Test
    public void shouldSkipTaskThatFailsToDeleteAndCarryOnWithTheRest() {
        final ProcessInstance bad = startCaseResultsAt(1, true);
        final ProcessInstance good1 = startCaseResultsAt(2, false);
        final ProcessInstance good2 = startCaseResultsAt(3, false);
        final String badTaskId = remandTaskIdFor(bad);
        final String good1TaskId = remandTaskIdFor(good1);
        final String good2TaskId = remandTaskIdFor(good2);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(10, false)).payloadAsJsonObject();

        assertThat(response.getInt("processed"), is(2));
        assertThat(taskIds(response), containsInAnyOrder(good1TaskId, good2TaskId));
        assertThat(response.getInt("failed"), is(1));
        final JsonObject failedTask = response.getJsonArray("failedTasks").getJsonObject(0);
        assertThat(failedTask.getString("taskId"), is(badTaskId));
        assertThat(failedTask.getString("processInstanceId"), is(bad.getId()));
        assertThat(failedTask.getString("error").contains("listener failed"), is(true));
        assertThat(response.getInt("remaining"), is(1));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(bad.getId()).count(), is(1L));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(good1.getId()).count(), is(0L));
        assertThat(runtimeService.createProcessInstanceQuery().processInstanceId(good2.getId()).count(), is(0L));
    }

    @Test
    public void shouldFillBatchWithTasksBehindFailedOnes() {
        startCaseResultsAt(1, true);
        startCaseResultsAt(2, true);
        startCaseResultsAt(3, false);
        startCaseResultsAt(4, false);
        startCaseResultsAt(5, false);

        final JsonObject first = api.deleteRemandAncillaryDocumentsTasks(envelope(2, false)).payloadAsJsonObject();
        assertThat(first.getInt("processed"), is(2));
        assertThat(first.getInt("failed"), is(2));
        assertThat(first.getInt("remaining"), is(3));

        final JsonObject second = api.deleteRemandAncillaryDocumentsTasks(envelope(2, false)).payloadAsJsonObject();
        assertThat(second.getInt("processed"), is(1));
        assertThat(second.getInt("failed"), is(2));
        assertThat(second.getInt("remaining"), is(2));
    }

    @Test
    public void shouldStopAfterMaxFailuresInOneCall() {
        setField(api, "maxFailuresPerCall", 2);
        startCaseResultsAt(1, true);
        startCaseResultsAt(2, true);
        startCaseResultsAt(3, true);
        startCaseResultsAt(4, false);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(2, false)).payloadAsJsonObject();

        assertThat(response.getInt("processed"), is(0));
        assertThat(response.getInt("failed"), is(2));
        assertThat(response.getInt("remaining"), is(4));
    }

    @Test
    public void shouldReportNoFailuresWhenAllTasksAreDeleted() {
        startCaseResults("MAGISTRATES", true);

        final JsonObject response = api.deleteRemandAncillaryDocumentsTasks(envelope(10, false)).payloadAsJsonObject();

        assertThat(response.getInt("failed"), is(0));
        assertThat(response.getJsonArray("failedTasks").size(), is(0));
    }

    @Test
    public void shouldRejectInvalidBatchSize() {
        assertThrows(BadRequestException.class, () -> api.deleteRemandAncillaryDocumentsTasks(envelope(0, false)));
        assertThrows(BadRequestException.class, () -> api.deleteRemandAncillaryDocumentsTasks(envelope(501, false)));
    }

    @Test
    public void shouldRequireUserId() {
        final JsonEnvelope noUser = envelopeFrom(metadataBuilder().withId(randomUUID()).withName(ACTION),
                createObjectBuilder().add("batchSize", 10).build());

        assertThrows(IllegalArgumentException.class, () -> api.deleteRemandAncillaryDocumentsTasks(noUser));
    }

    private void assertNoHistoryLeftFor(final String processInstanceId, final String taskId) {
        assertThat(historyService.createHistoricProcessInstanceQuery().processInstanceId(processInstanceId).count(), is(0L));
        assertThat(historyService.createHistoricActivityInstanceQuery().processInstanceId(processInstanceId).count(), is(0L));
        assertThat(historyService.createHistoricTaskInstanceQuery().taskId(taskId).count(), is(0L));
        assertThat(historyService.createHistoricVariableInstanceQuery().processInstanceId(processInstanceId).count(), is(0L));
        assertThat(historyService.createHistoricDetailQuery().processInstanceId(processInstanceId).count(), is(0L));
    }

    private ProcessInstance startCaseResults(final String businessKey, final String jurisdiction) {
        return runtimeService.startProcessInstanceByKey(CASE_RESULTS, businessKey,
                ImmutableMap.of("jurisdiction", jurisdiction, "hasCustodialResults", true));
    }

    private static JsonObjectBuilder prefixed(final int batchSize, final boolean dryRun, final String businessKeyPrefix) {
        return createObjectBuilder().add("batchSize", batchSize).add("dryRun", dryRun).add("businessKeyPrefix", businessKeyPrefix);
    }

    private ProcessInstance startCaseResultsAt(final int minute, final boolean failOnDelete) {
        ClockUtil.setCurrentTime(new Date(1_700_000_000_000L + minute * 60_000L));
        return runtimeService.startProcessInstanceByKey(CASE_RESULTS, randomUUID().toString(),
                ImmutableMap.of("jurisdiction", "MAGISTRATES", "hasCustodialResults", true, "failOnDelete", failOnDelete));
    }

    private ProcessInstance startCaseResults(final String jurisdiction, final boolean hasCustodialResults) {
        return runtimeService.startProcessInstanceByKey(CASE_RESULTS, randomUUID().toString(),
                ImmutableMap.of("jurisdiction", jurisdiction, "hasCustodialResults", hasCustodialResults));
    }

    private String remandTaskIdFor(final ProcessInstance processInstance) {
        final Task task = taskService.createTaskQuery().processInstanceId(processInstance.getId())
                .taskDefinitionKey(SEND_DOCUMENTS_TO_PRISON).singleResult();
        return task.getId();
    }

    private long remandTaskCount() {
        return taskService.createTaskQuery().processDefinitionKey(CASE_RESULTS).taskDefinitionKey(SEND_DOCUMENTS_TO_PRISON).count();
    }

    private static List<String> taskIds(final JsonObject response) {
        return response.getJsonArray("taskIds").getValuesAs(JsonString.class).stream()
                .map(JsonString::getString).collect(Collectors.toList());
    }

    private static JsonEnvelope envelope(final int batchSize, final boolean dryRun) {
        return envelope(createObjectBuilder().add("batchSize", batchSize).add("dryRun", dryRun));
    }

    private static JsonEnvelope envelope(final JsonObjectBuilder payload) {
        return envelopeFrom(metadataBuilder().withId(randomUUID()).withName(ACTION).withUserId(USER_ID.toString()),
                payload.build());
    }
}
