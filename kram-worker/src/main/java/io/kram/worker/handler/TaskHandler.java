package io.kram.worker.handler;

import java.util.Map;

@FunctionalInterface
public interface TaskHandler {
    Map<String, String> execute(TaskContext context) throws Exception;

    /** Override for named outgoing graph routes. DAG handlers can keep the default. */
    default String outcome(Map<String, String> output) { return "default"; }
}
