"""Run Python task handlers through Kram's language-neutral worker API."""

import argparse
import json
from pathlib import Path
import sys
import threading
import time
from urllib.error import URLError

from client import (ApiError, TERMINAL_STATUSES, add_connection_arguments,
                    client_from_args, path_segment)
from handlers import HANDLER_TYPES, execute


def task_path(assignment, action):
    return (f"/workflows/{path_segment(assignment['workflowId'])}/tasks/"
            f"{path_segment(assignment['task']['id'])}/{action}")


def command(assignment, generation):
    return {"token": assignment["lease"]["token"], "generation": generation}


class Heartbeats:
    """Renew membership before task leases; a fenced worker stops reporting."""

    def __init__(self, client, generation):
        self.client, self.generation = client, generation
        self.assignment = None
        self.error = None
        self.lock = threading.Lock()
        self.stopped = threading.Event()
        self.thread = threading.Thread(target=self.run, name="kram-heartbeats", daemon=True)

    def run(self):
        while not self.stopped.wait(5):
            try:
                with self.lock:
                    self.client.request("POST", "/workers/heartbeat",
                                        {"generation": self.generation, "lifetimeSeconds": 60})
                    if self.assignment is not None:
                        self.client.request("POST", task_path(self.assignment, "heartbeat"),
                                            {**command(self.assignment, self.generation), "leaseSeconds": 30})
            except Exception as error:
                self.error = error
                self.stopped.set()

    def check(self):
        if self.error is not None:
            raise RuntimeError(f"Worker heartbeat failed; stopping this generation: {self.error}")

    def track(self, assignment):
        with self.lock:
            self.check()
            self.assignment = assignment

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *_):
        self.stopped.set()
        self.thread.join()


def complete(client, assignment, generation, output):
    body = {**command(assignment, generation), "output": output, "outcome": "default"}
    for attempt in range(3):
        try:
            return client.request("POST", task_path(assignment, "complete"), body)
        except ApiError as error:
            if error.status != 429 and error.status < 500:
                raise
            if attempt == 2:
                raise
        except (URLError, TimeoutError, ConnectionError):
            if attempt == 2:
                raise
        # Only completion has a retryable receipt, with the exact same body/token.
        time.sleep(0.2 * (attempt + 1))


def active_workflows(client):
    after = None
    while True:
        page = client.request("GET", "/workflows?limit=100" +
                              (f"&after={path_segment(after)}" if after else ""))
        if not page:
            return
        for workflow in page:
            yield workflow["id"]
        after = page[-1]["id"]


def run_assignment(client, assignment, generation, heartbeats, state_dir):
    client.request("POST", task_path(assignment, "start"), command(assignment, generation))
    heartbeats.track(assignment)
    try:
        try:
            output = execute(assignment, state_dir)
        except (ValueError, KeyError, OSError) as error:
            # A handler failure is distinct from an ambiguous API reply. Network
            # failures never become business failures and are recovered by lease.
            heartbeats.track(None)
            client.request("POST", task_path(assignment, "fail"),
                           {**command(assignment, generation), "error": str(error)})
            print(json.dumps({"task": assignment["task"]["id"], "status": "reported failure"}), flush=True)
            return
        heartbeats.track(None)
        complete(client, assignment, generation, output)
        print(json.dumps({"workflowId": assignment["workflowId"], "task": assignment["task"]["id"],
                          "status": "COMPLETED", "output": output}), flush=True)
    finally:
        # Avoid renewing a task whose completion or failure was already accepted.
        with heartbeats.lock:
            heartbeats.assignment = None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_connection_arguments(parser, default_token="python-worker-token")
    parser.add_argument("--workflow", help="Process one workflow and exit; otherwise scan active workflows")
    parser.add_argument("--state-dir", type=Path, default=Path(".runtime/python-example"))
    parser.add_argument("--timeout", type=float, default=120, help="Deadline in seconds in single-workflow mode")
    args = parser.parse_args()
    if not 0 < args.timeout < float("inf"):
        parser.error("--timeout must be positive and finite")
    client = client_from_args(args)
    registration = client.request("POST", "/workers/register",
                                  {"kinds": ["machine"], "types": HANDLER_TYPES, "lifetimeSeconds": 60})
    generation = registration["generation"]
    print(json.dumps({"worker": registration["id"], "generation": generation, "types": HANDLER_TYPES}), flush=True)
    deadline = time.monotonic() + args.timeout
    with Heartbeats(client, generation) as heartbeats:
        while True:
            heartbeats.check()
            if args.workflow:
                summary = client.request("GET", f"/workflows/{path_segment(args.workflow)}")
                if summary["status"] in TERMINAL_STATUSES:
                    print(json.dumps(summary), flush=True)
                    if summary["status"] != "COMPLETED":
                        raise RuntimeError(f"Workflow ended with {summary['status']}")
                    return
                if time.monotonic() >= deadline:
                    raise TimeoutError("Timed out waiting for workflow completion")
            worked = False
            workflows = [args.workflow] if args.workflow else active_workflows(client)
            for workflow_id in workflows:
                heartbeats.check()
                # Never retry a claim blindly: a lost reply may have acquired work.
                assignment = client.request("POST", f"/workflows/{path_segment(workflow_id)}/claim",
                                            {"generation": generation, "leaseSeconds": 30})
                if assignment is not None:
                    run_assignment(client, assignment, generation, heartbeats, args.state_dir)
                    worked = True
            if not worked:
                time.sleep(0.25)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass  # In-flight work is recovered when its lease expires.
    except (OSError, ValueError, RuntimeError) as error:
        print(f"Worker stopped: {error}", file=sys.stderr)
        sys.exit(1)
