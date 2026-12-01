"""Observe durable Kram audit events over HTTP, optionally woken by Kafka.

Kafka values contain Kram's versioned binary envelope, not naked JSON. A
workflow.changed message is a notification to read authoritative state through
the API, not permission to execute a task. See README.md for both launch modes.
"""

import argparse
import json
import math
from pathlib import Path
import struct
import sys
import time
from uuid import UUID

from client import add_connection_arguments, client_from_args, path_segment


TERMINAL = {"COMPLETED", "FAILED", "CANCELLED", "COMPENSATED", "COMPENSATION_FAILED"}
MAX_ENVELOPE_BYTES = 8 * 1024 * 1024


def decode_envelope(data):
    """Decode the v1 contract implemented by io.kram.broker.MessageCodec."""
    if not isinstance(data, bytes) or len(data) > MAX_ENVELOPE_BYTES:
        raise ValueError("Invalid broker envelope size")
    offset = 0

    def take(length):
        nonlocal offset
        if length < 0 or length > len(data) - offset:
            raise ValueError("Truncated or invalid broker envelope length")
        value = data[offset:offset + length]
        offset += length
        return value

    def integer():
        return struct.unpack(">i", take(4))[0]

    def string():
        length = integer()
        if length < 0 or length > 65536:
            raise ValueError("Invalid broker envelope string length")
        return take(length).decode("utf-8")

    if integer() != 1:
        raise ValueError("Unsupported broker envelope version")
    message_id = str(UUID(bytes=take(16)))
    topic, key = string(), string()
    if not topic.strip():
        raise ValueError("Broker envelope topic is required")
    count = integer()
    if not 0 <= count <= 100:
        raise ValueError("Invalid broker envelope header count")
    headers = {}
    for _ in range(count):
        name, value = string(), string()
        if name in headers:
            raise ValueError("Duplicate broker envelope header")
        headers[name] = value
    payload = take(integer())
    if offset != len(data):
        raise ValueError("Trailing broker envelope data")
    return {"id": message_id, "topic": topic, "key": key,
            "headers": headers, "payload": payload}


def print_event(event):
    print(json.dumps(event, ensure_ascii=False, sort_keys=True), flush=True)


class AuditWatcher:
    """A per-process audit cursor; a durable sink should key by workflow/sequence.

    Repeated wakeups do not repeat output within a run. Restarting this example
    intentionally replays history from sequence zero. Persist the cursor together
    with your business sink if it must resume across processes.
    """

    def __init__(self, client, workflow_id, emit=print_event, page_size=100):
        self.client = client
        self.workflow_id = str(UUID(workflow_id))
        self.path = "/workflows/" + path_segment(self.workflow_id)
        self.emit = emit
        self.page_size = page_size
        self.sequence = 0
        self.status = None

    def refresh(self):
        # Read state before audit. If this state is terminal, the following audit
        # read includes its final events, which were committed atomically with it.
        summary = self.client.request("GET", self.path)
        while True:
            events = self.client.request(
                "GET", f"{self.path}/audit?after={self.sequence}&limit={self.page_size}")
            for event in events:
                sequence = event["sequence"]
                if sequence <= self.sequence:
                    raise ValueError("Audit events must have increasing sequences")
                self.emit({"workflowId": self.workflow_id, **event})
                # Advance only after the application callback succeeds.
                self.sequence = sequence
            if len(events) < self.page_size:
                break
        self.status = summary["status"]
        return self.status in TERMINAL


def handle_message(message, watcher, topic):
    """Return terminal state for matching wakeups, or None for other messages.

    Callers may commit the offset only when this function returns successfully.
    """
    envelope = decode_envelope(message)
    if envelope["topic"] != topic:
        raise ValueError("Broker envelope topic mismatch")
    if envelope["headers"].get("type") != "workflow.changed":
        return None
    payload = json.loads(envelope["payload"])
    if str(UUID(payload["workflowId"])) != envelope["key"]:
        raise ValueError("Broker envelope workflow key mismatch")
    if envelope["key"] != watcher.workflow_id:
        return None  # This example intentionally observes one workflow.
    print(f"Kafka workflow.changed: {watcher.workflow_id}", file=sys.stderr, flush=True)
    return watcher.refresh()


def observe_polling(watcher, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if watcher.refresh():
            return watcher.status
        time.sleep(min(0.5, max(0, deadline - time.monotonic())))
    raise TimeoutError("Workflow did not finish before the observer timeout")


def observe_kafka(watcher, bootstrap, topic, group, timeout, kafka_config=None):
    try:
        from confluent_kafka import Consumer, KafkaError, KafkaException
    except ImportError as error:
        raise RuntimeError("Install examples/python/requirements-kafka.txt for Kafka mode") from error

    config = dict(kafka_config or {})
    # Keep these invariants even when a deployment supplies TLS/SASL settings.
    config.update({"bootstrap.servers": bootstrap, "group.id": group,
                   "enable.auto.commit": False, "enable.auto.offset.store": False,
                   "auto.offset.reset": "earliest"})
    consumer = Consumer(config)
    # Connection loss and an as-yet-uncreated outbox topic can recover. Other
    # errors (including authentication/authorization) must not be hidden.
    transient_errors = {KafkaError._ALL_BROKERS_DOWN, KafkaError._TRANSPORT,
                        KafkaError._TIMED_OUT, KafkaError._RESOLVE,
                        KafkaError.UNKNOWN_TOPIC_OR_PART}
    deadline = time.monotonic() + timeout
    # Allow the initial consumer-group join before the first recovery scan.
    next_recovery = time.monotonic() + 5
    observed_notification = False
    next_warning = 0
    try:
        consumer.subscribe([topic], on_assign=lambda _consumer, _partitions:
                           print("Kafka observer ready", file=sys.stderr, flush=True))
        while time.monotonic() < deadline:
            message = consumer.poll(min(0.5, max(0, deadline - time.monotonic())))
            terminal = False
            if message is not None and message.error():
                error = message.error()
                if error.fatal() or error.code() not in transient_errors:
                    raise KafkaException(error)
                if time.monotonic() >= next_warning:
                    print("Kafka temporarily unavailable; HTTP recovery remains active",
                          file=sys.stderr, flush=True)
                    next_warning = time.monotonic() + 5
                message = None
                time.sleep(0.1)
            if message is not None:
                result = handle_message(message.value(), watcher, topic)
                terminal = bool(result)
                observed_notification = observed_notification or result is not None
                # A callback/HTTP/decode failure escapes before this commit. On
                # restart the record is delivered again from the committed offset.
                committed = consumer.commit(message=message, asynchronous=False)
                for partition in committed:
                    if partition.error is not None:
                        raise KafkaException(partition.error)
            if terminal:
                return watcher.status
            if time.monotonic() >= next_recovery:
                # Outbox notifications are at least once and can be delayed. API
                # recovery also covers reconnects and already-completed instances.
                if watcher.refresh():
                    if not observed_notification:
                        print("Workflow finished via HTTP recovery before Kafka delivered a notification",
                              file=sys.stderr, flush=True)
                    return watcher.status
                next_recovery = time.monotonic() + 2
    finally:
        consumer.close()
    raise TimeoutError("Workflow did not finish before the observer timeout")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    add_connection_arguments(parser, default_token="admin-token")
    parser.add_argument("--workflow", required=True, help="Workflow UUID to observe")
    parser.add_argument("--bootstrap", help="Kafka bootstrap address; omit for HTTP audit polling")
    parser.add_argument("--topic", default="kram-workflows")
    parser.add_argument("--group", default="python-order-events",
                        help="Use a distinct group for each concurrent observer")
    parser.add_argument("--kafka-config", type=Path, help="JSON librdkafka TLS/SASL properties")
    parser.add_argument("--timeout", type=float, default=120)
    args = parser.parse_args()
    if not math.isfinite(args.timeout) or args.timeout <= 0:
        parser.error("--timeout must be finite and positive")
    if args.kafka_config and not args.bootstrap:
        parser.error("--kafka-config requires --bootstrap")
    try:
        watcher = AuditWatcher(client_from_args(args), args.workflow)
        if args.bootstrap:
            config = json.loads(args.kafka_config.read_text(encoding="utf-8")) if args.kafka_config else None
            if config is not None and not isinstance(config, dict):
                raise ValueError("--kafka-config must contain a JSON object")
            status = observe_kafka(watcher, args.bootstrap, args.topic, args.group, args.timeout, config)
        else:
            status = observe_polling(watcher, args.timeout)
        print_event({"workflowId": watcher.workflow_id, "status": status})
        return 0 if status == "COMPLETED" else 2
    except KeyboardInterrupt:
        return 130
    except Exception as error:
        print(f"Observer failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
