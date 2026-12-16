"""Adapt an order.placed business event into a workflow using the public API."""

import argparse
import hashlib
import json
from pathlib import Path
import sys
from uuid import uuid4

from client import add_connection_arguments, client_from_args
from handlers import order_total


def definition_from_event(event, idempotency_key=None):
    if not isinstance(event, dict) or event.get("type") != "order.placed":
        raise ValueError("Expected an order.placed event")
    if not isinstance(event.get("id"), str) or not event["id"].strip():
        raise ValueError("Event requires a nonempty id")
    order = event.get("data")
    order_total(order)
    inputs = {key: order[key] for key in ("orderId", "customerEmail", "currency")}
    # The wire contract is Map<String,String>, including task outputs.
    inputs.update(eventId=event["id"], items=json.dumps(order["items"], sort_keys=idempotency_key is not None))
    tasks = []
    previous = []
    for task_id, handler in (("validate/order", "python.validate-order"),
                             ("price/order", "python.price-order"),
                             ("receipt/order", "python.write-receipt")):
        tasks.append({"id": task_id, "type": handler, "kind": "machine",
                      "dependencies": previous, "input": inputs, "timeout": "PT1M",
                      "retryPolicy": {"maxAttempts": 3, "initialDelay": "PT1S",
                                      "multiplier": 2, "maxDelay": "PT10S"},
                      "priority": 0, "compensationType": None})
        previous = [task_id]
    # Definition names are global. Include the inputs so unrelated orders from
    # different actors can share a key without colliding on an immutable revision.
    if idempotency_key is None:
        suffix = uuid4().hex
    else:
        identity = json.dumps([idempotency_key, inputs], sort_keys=True)
        suffix = hashlib.sha256(identity.encode("utf-8")).hexdigest()
    return {"name": "python-order-" + suffix, "revision": 1,
            "concurrencyLimit": 1, "tasks": tasks, "graph": None}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_connection_arguments(parser)
    parser.add_argument("--event", type=Path, default=Path(__file__).with_name("order-placed.json"))
    parser.add_argument("--idempotency-key", help="Reuse this key and order to recover the same workflow on retry")
    args = parser.parse_args()
    event = json.loads(args.event.read_text(encoding="utf-8-sig"))
    definition = definition_from_event(event, args.idempotency_key)
    result = client_from_args(args).request("POST", "/workflows", definition, idempotency_key=args.idempotency_key)
    print(json.dumps(result), flush=True)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError) as error:
        print(f"Submission failed: {error}", file=sys.stderr)
        sys.exit(1)
