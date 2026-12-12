package io.kram.server.http;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import io.kram.engine.domain.WorkflowDefinition;
import io.kram.server.json.JsonCodec;
import java.util.HashSet;
import java.util.List;

/** Read-only transport diagnostics. Domain construction remains the authority on validity. */
public final class DefinitionValidation {
    private DefinitionValidation() { }

    /** Paths are JSON Pointers; an empty path identifies the complete candidate. */
    public record Issue(String path, String message, String taskId) { }
    public record Result(boolean valid, List<Issue> issues) { }

    public static Result validate(String candidateJson, JsonCodec json) {
        var candidate = java.util.Objects.requireNonNull(json.read(candidateJson, JsonNode.class));
        if (!candidate.isObject()) return invalid("", "Expected a workflow definition object", null);
        try {
            // Read the original decimal tokens, as publication does. A JsonNode round trip
            // can round fractional seconds through double and hide nanosecond differences.
            json.read(candidateJson, WorkflowDefinition.class);
            return new Result(true, List.of());
        } catch (IllegalArgumentException failure) {
            JsonMappingException mapping = null;
            Throwable cause = failure;
            while (cause.getCause() != null) {
                cause = cause.getCause();
                if (cause instanceof JsonMappingException found) mapping = found;
            }
            String path = "";
            if (mapping != null) {
                var pointer = new StringBuilder();
                for (var reference : mapping.getPath()) {
                    if (reference.getFieldName() != null) pointer.append('/').append(escape(reference.getFieldName()));
                    else if (reference.getIndex() >= 0) pointer.append('/').append(reference.getIndex());
                }
                path = pointer.toString();
            }
            String message;
            if (mapping instanceof UnrecognizedPropertyException) message = "Unknown field";
            else if (cause instanceof JsonMappingException) message = "Invalid value or JSON type";
            else if (cause instanceof NullPointerException) message = "Required value is missing or null";
            else message = cause.getMessage() == null ? "Invalid workflow definition" : cause.getMessage();
            path = locate(candidate, path, message);
            String taskId = null;
            if (path.startsWith("/tasks/")) {
                String index = path.substring(7).split("/", 2)[0];
                try { taskId = candidate.path("tasks").path(Integer.parseInt(index)).path("id").textValue(); }
                catch (NumberFormatException ignored) { }
            }
            if (message.length() > 512) message = message.substring(0, 512);
            return invalid(path, message, taskId);
        }
    }

    private static Result invalid(String path, String message, String taskId) {
        return new Result(false, List.of(new Issue(path, message, taskId)));
    }

    /** Refine constructor-level failures without introducing a second set of validation rules. */
    private static String locate(JsonNode candidate, String path, String message) {
        if (!path.isEmpty()) {
            var value = candidate.at(path);
            if (message.equals("Task id, type and kind are required")) {
                for (String field : List.of("id", "type", "kind")) if (blank(value.path(field))) return path + "/" + field;
            }
            if (message.equals("Timeout must be positive")) return path + "/timeout";
            if (message.equals("Compensation type cannot be blank")) return path + "/compensationType";
            if (message.equals("Positive graph visit limit required")) return path + "/maxVisits";
            if (message.equals("Invalid edge")) {
                for (String field : List.of("from", "outcome", "to")) if (blank(value.path(field))) return path + "/" + field;
            }
            if (message.equals("Required value is missing or null")) {
                List<String> required = path.matches("/tasks/[0-9]+") ? List.of("dependencies", "input", "timeout", "retryPolicy")
                        : path.matches("/tasks/[0-9]+/retryPolicy") ? List.of("initialDelay", "maxDelay")
                        : path.equals("/graph") ? List.of("edges", "forkJoins") : List.of();
                for (String field : required) {
                    if (value.isObject() && !value.hasNonNull(field)) return path + "/" + field;
                }
            }
            return path;
        }
        if (message.equals("Workflow name is required")) return "/name";
        if (message.equals("Tasks, positive concurrency and revision required")) {
            if (candidate.path("tasks").isEmpty()) return "/tasks";
            if (candidate.path("concurrencyLimit").asInt() < 1) return "/concurrencyLimit";
            return "/revision";
        }
        var tasks = candidate.path("tasks");
        var seen = new HashSet<String>();
        for (int index = 0; index < tasks.size(); index++) {
            var task = tasks.path(index);
            String id = task.path("id").asText();
            if (message.equals("Duplicate task: " + id) && !seen.add(id)) return "/tasks/" + index + "/id";
            if (message.equals("Unknown dependency: " + id)) return "/tasks/" + index + "/dependencies";
            if (message.equals("Task id uses a reserved runtime namespace") && id.startsWith("compensate/")) return "/tasks/" + index + "/id";
            if (message.equals("Routed graphs use edges rather than dependency joins") && !task.path("dependencies").isEmpty()) return "/tasks/" + index + "/dependencies";
        }
        if (message.startsWith("Workflow dependencies must be acyclic")) return "/tasks";
        var graph = candidate.path("graph");
        if (graph.isObject()) {
            var ids = new HashSet<String>();
            tasks.forEach(task -> ids.add(task.path("id").asText()));
            if (message.equals("Unknown entry or sink")) return ids.contains(graph.path("entry").asText()) ? "/graph/sink" : "/graph/entry";
            var edges = graph.path("edges");
            var routes = new HashSet<List<String>>();
            for (int index = 0; index < edges.size(); index++) {
                var edge = edges.path(index);
                String from = edge.path("from").asText(), to = edge.path("to").asText();
                if (message.equals("Unknown edge endpoint or outgoing edge from sink")) {
                    if (!ids.contains(from) || from.equals(graph.path("sink").asText())) return "/graph/edges/" + index + "/from";
                    if (!ids.contains(to)) return "/graph/edges/" + index + "/to";
                }
                if (message.equals("Duplicate edge") && !routes.add(List.of(from, edge.path("outcome").asText(), to))) return "/graph/edges/" + index;
            }
            return "/graph";
        }
        if (!candidate.hasNonNull("tasks")) return "/tasks";
        return path;
    }

    private static boolean blank(JsonNode value) { return value.isMissingNode() || value.isNull() || value.asText().isBlank(); }
    private static String escape(String value) { return value.replace("~", "~0").replace("/", "~1"); }
}
