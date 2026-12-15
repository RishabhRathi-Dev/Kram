# A visual tour of Kram

These captures show the real browser console running against a disposable local
PostgreSQL database and Kram's built-in `echo` worker. The examples use sample
data. Screenshots show the current UI; the recording uses the same engine, API,
and worker as the local runtime.

## Design a workflow

![Diamond workflow on the canvas, with validate selected and its inputs and timeout visible](media/workflow-designer.png)

The [diamond example](../examples/diamond.json) starts with `validate`, makes `a`
and `b` eligible in parallel, then joins at `finish`. Select a node to edit its
handler, dependencies, inputs, and execution settings. Layout belongs to the
draft; the published definition contains workflow behavior.

## Publish, run, and inspect

![Recorded console walkthrough: validate the diamond, publish revision 1, start a run, inspect four successful tasks, and load audit history](media/publish-run-inspect.gif)

The silent, looping recording follows these steps. Pauses allow the UI to be read;
its duration is not a performance measurement.

1. **1 Validate** checks the candidate definition on the server.
2. **2 Publish** creates revision 1. The console confirms that no run has started.
3. **▷ Run** starts one instance of that published definition.
4. **Runs & human tasks → Open latest run started here** shows the completed run.
5. **Audit history → Load / refresh audit** shows actor-attributed events.

The capture script verifies that publication created no instance, the workflow
reached `COMPLETED`, and every task reached `SUCCESS`. For a static view, use the
screenshots below. [Open the recording directly](media/publish-run-inspect.gif).

## Inspect the result

![Selected run at revision 1 in COMPLETED state, with a, b, finish, and validate all in SUCCESS state](media/completed-run.png)

The run inspector shows the immutable definition revision and each task's state.
Audit history, human tasks, and reviewed instance migration are available below
the task table. The workflow canvas remains an authoring view; task execution
states appear in the run inspector.

## Route a human review

![Parallel-loop workflow with fork, parallel a and b branches, a human review task, and again and approve routes](media/parallel-loop.png)

The [parallel-loop example](../examples/parallel-loop.json) joins both branches at
the human `review` task. `again` returns to `fork`; `approve` proceeds to `finish`.
This screenshot shows the editable graph, with `review` selected. The
[workflow guide](workflow-evolution.md#graph-execution) diagrams the routes and
explains visit bounds and fork/join behavior.

To try it yourself, follow the [quick start](../README.md#quick-start) and
[console guide](../kram-console/README.md#author-and-release-a-workflow).
Contributors can [refresh these assets](media/README.md).
