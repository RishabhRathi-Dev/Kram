package io.kram.worker.handler;

import java.util.Map;

@FunctionalInterface
public interface TaskHandler {
    Map<String, String> execute(TaskContext context) throws Exception;
}
