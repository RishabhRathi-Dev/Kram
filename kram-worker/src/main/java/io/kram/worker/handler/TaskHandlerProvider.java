package io.kram.worker.handler;

import java.util.Map;

/** Register implementations with ServiceLoader in worker plugin jars. */
public interface TaskHandlerProvider { Map<String, TaskHandler> handlers(); }
