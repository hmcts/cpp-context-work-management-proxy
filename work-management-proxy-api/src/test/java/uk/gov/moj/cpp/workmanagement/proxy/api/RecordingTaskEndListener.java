package uk.gov.moj.cpp.workmanagement.proxy.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.camunda.bpm.engine.delegate.DelegateTask;
import org.camunda.bpm.engine.delegate.TaskListener;

/**
 * Stands in for businessprocesses' TasksCompletedListener (bound to the task "complete" and "delete" events) and records
 * the variables it would read, so tests can assert they are present when the task ends.
 */
public class RecordingTaskEndListener implements TaskListener {

    private static final List<Map<String, Object>> ENDED_TASK_VARIABLES = new ArrayList<>();

    @Override
    public void notify(final DelegateTask delegateTask) {
        // stands in for a broken task whose real listener throws (e.g. MandatoryTaskVariablesNotFoundException)
        if (Boolean.TRUE.equals(delegateTask.getVariable("failOnDelete"))) {
            throw new IllegalStateException("listener failed for task " + delegateTask.getId());
        }
        final Map<String, Object> variables = new HashMap<>(delegateTask.getVariablesLocal());
        variables.put("taskId", delegateTask.getId());
        variables.put("eventName", delegateTask.getEventName());
        ENDED_TASK_VARIABLES.add(variables);
    }

    public static List<Map<String, Object>> endedTaskVariables() {
        return ENDED_TASK_VARIABLES;
    }

    public static void reset() {
        ENDED_TASK_VARIABLES.clear();
    }
}
