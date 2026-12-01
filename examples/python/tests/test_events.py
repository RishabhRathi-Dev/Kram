"""Contract and delivery tests; no Kafka client or running server is required."""

import json
from pathlib import Path
import struct
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from events import AuditWatcher, decode_envelope, handle_message, observe_kafka


WORKFLOW = "12345678-1234-5678-9abc-123456789abc"
MESSAGE = "abcdefab-1234-5678-9abc-123456789abc"
TOPIC = "kram-workflows"


def integer(value):
    return struct.pack(">i", value)


def string(value):
    data = value.encode("utf-8")
    return integer(len(data)) + data


def envelope(payload=None, headers=None, key=WORKFLOW, topic=TOPIC):
    if payload is None:
        payload = json.dumps({"id": MESSAGE, "workflowId": WORKFLOW, "version": 3,
                              "at": "2026-11-29T00:00:00Z"}).encode("utf-8")
    if headers is None:
        headers = [("type", "workflow.changed")]
    return (integer(1) + UUID(MESSAGE).bytes + string(topic) + string(key)
            + integer(len(headers))
            + b"".join(string(name) + string(value) for name, value in headers)
            + integer(len(payload)) + payload)


class EnvelopeTest(unittest.TestCase):
    def test_decodes_uuid_utf8_and_json_payload(self):
        decoded = decode_envelope(envelope(headers=[("type", "workflow.changed"), ("name", "कर्म")]))
        self.assertEqual(MESSAGE, decoded["id"])
        self.assertEqual(WORKFLOW, decoded["key"])
        self.assertEqual("कर्म", decoded["headers"]["name"])
        self.assertEqual(WORKFLOW, json.loads(decoded["payload"])["workflowId"])

    def test_rejects_truncation_at_every_byte(self):
        data = envelope()
        for length in range(len(data)):
            with self.subTest(length=length), self.assertRaises(ValueError):
                decode_envelope(data[:length])

    def test_rejects_corrupt_bounds_headers_versions_and_trailing_data(self):
        prefix = integer(1) + UUID(MESSAGE).bytes
        cases = [integer(2) + envelope()[4:], prefix + integer(-1),
                 prefix + integer(65537),
                 prefix + string(TOPIC) + string(WORKFLOW) + integer(101),
                 prefix + string(TOPIC) + string(WORKFLOW) + integer(-1),
                 prefix + string(TOPIC) + string(WORKFLOW) + integer(0) + integer(-1),
                 envelope(headers=[("type", "a"), ("type", "b")]),
                 envelope(topic=""), envelope() + b"x", b"x" * (8 * 1024 * 1024 + 1)]
        for data in cases:
            with self.subTest(length=len(data)), self.assertRaises(ValueError):
                decode_envelope(data)


class FakeClient:
    def __init__(self, status="COMPLETED"):
        self.status = status
        self.calls = []
        self.pages = [[{"sequence": 1, "action": "SUBMITTED"},
                       {"sequence": 2, "action": "COMPLETED"}], []]

    def request(self, method, path):
        self.calls.append((method, path))
        if "/audit?" in path:
            return self.pages.pop(0) if self.pages else []
        return {"status": self.status}


class AuditWatcherTest(unittest.TestCase):
    def test_terminal_state_is_read_before_draining_all_audit_pages(self):
        client, output = FakeClient(), []
        watcher = AuditWatcher(client, WORKFLOW, emit=output.append, page_size=2)
        self.assertTrue(watcher.refresh())
        self.assertEqual([1, 2], [event["sequence"] for event in output])
        self.assertEqual(("GET", "/workflows/" + WORKFLOW), client.calls[0])
        self.assertTrue(client.calls[2][1].endswith("after=2&limit=2"))
        watcher.refresh()
        self.assertEqual(2, len(output), "Duplicate wakeups must not replay processed events")

    def test_callback_failure_does_not_skip_unprocessed_event(self):
        client = FakeClient()
        def fail(_):
            raise RuntimeError("sink unavailable")
        watcher = AuditWatcher(client, WORKFLOW, emit=fail)
        with self.assertRaisesRegex(RuntimeError, "sink unavailable"):
            watcher.refresh()
        self.assertEqual(0, watcher.sequence)

    def test_filters_workflow_notifications_and_rejects_topic_key_mismatch(self):
        client = FakeClient()
        watcher = AuditWatcher(client, "00000000-0000-0000-0000-000000000000")
        self.assertIsNone(handle_message(envelope(), watcher, TOPIC))
        self.assertEqual([], client.calls)
        with self.assertRaisesRegex(ValueError, "topic mismatch"):
            handle_message(envelope(), watcher, "wrong-topic")
        with self.assertRaisesRegex(ValueError, "key mismatch"):
            handle_message(envelope(key="wrong-key"), watcher, TOPIC)


class KafkaDeliveryTest(unittest.TestCase):
    def make_consumer(self):
        class Consumer:
            def __init__(self, config):
                self.config = config
                self.committed = False
                self.closed = False

            def subscribe(self, topics, on_assign):
                self.topics = topics

            def poll(self, timeout):
                return SimpleNamespace(error=lambda: None, value=lambda: envelope())

            def commit(self, message, asynchronous):
                self.committed = True
                self.asynchronous = asynchronous
                return [SimpleNamespace(error=None)]

            def close(self):
                self.closed = True

        self.consumer = Consumer({})
        def create(config):
            self.consumer.config = config
            return self.consumer
        errors = SimpleNamespace(_ALL_BROKERS_DOWN=-187, _TRANSPORT=-195,
                                 _TIMED_OUT=-185, _RESOLVE=-193, UNKNOWN_TOPIC_OR_PART=3)
        return SimpleNamespace(Consumer=create, KafkaError=errors, KafkaException=RuntimeError)

    def test_commit_only_after_successful_callback(self):
        kafka = self.make_consumer()
        output = []
        def sink(event):
            self.assertFalse(self.consumer.committed)
            output.append(event)
        watcher = AuditWatcher(FakeClient(), WORKFLOW, emit=sink)
        with patch.dict(sys.modules, {"confluent_kafka": kafka}):
            self.assertEqual("COMPLETED", observe_kafka(watcher, "localhost:19092", TOPIC,
                                                       "example-group", 1))
        self.assertTrue(self.consumer.committed)
        self.assertFalse(self.consumer.asynchronous)
        self.assertFalse(self.consumer.config["enable.auto.commit"])
        self.assertFalse(self.consumer.config["enable.auto.offset.store"])
        self.assertTrue(self.consumer.closed)
        self.assertEqual(2, len(output))

    def test_failed_callback_leaves_offset_uncommitted(self):
        kafka = self.make_consumer()
        def fail(_):
            raise RuntimeError("sink unavailable")
        watcher = AuditWatcher(FakeClient(), WORKFLOW, emit=fail)
        with patch.dict(sys.modules, {"confluent_kafka": kafka}):
            with self.assertRaisesRegex(RuntimeError, "sink unavailable"):
                observe_kafka(watcher, "localhost:19092", TOPIC, "example-group", 1)
        self.assertFalse(self.consumer.committed)
        self.assertTrue(self.consumer.closed)

    def test_transient_broker_loss_keeps_http_recovery_active(self):
        kafka = self.make_consumer()
        clock = [0]
        def poll(_timeout):
            clock[0] = 6
            error = SimpleNamespace(fatal=lambda: False, code=lambda: kafka.KafkaError._TRANSPORT)
            return SimpleNamespace(error=lambda: error)
        self.consumer.poll = poll
        watcher = AuditWatcher(FakeClient(), WORKFLOW, emit=lambda _: None)
        with patch.dict(sys.modules, {"confluent_kafka": kafka}), \
                patch("events.time.monotonic", side_effect=lambda: clock[0]), \
                patch("events.time.sleep"):
            self.assertEqual("COMPLETED", observe_kafka(watcher, "localhost:19092", TOPIC,
                                                       "example-group", 10))
        self.assertFalse(self.consumer.committed)
        self.assertTrue(self.consumer.closed)

    def test_authentication_failure_is_fatal_without_committing(self):
        kafka = self.make_consumer()
        error = SimpleNamespace(fatal=lambda: False, code=lambda: 58)  # SASL_AUTHENTICATION_FAILED
        self.consumer.poll = lambda _timeout: SimpleNamespace(error=lambda: error)
        watcher = AuditWatcher(FakeClient(), WORKFLOW, emit=lambda _: None)
        with patch.dict(sys.modules, {"confluent_kafka": kafka}), self.assertRaises(RuntimeError):
            observe_kafka(watcher, "localhost:19092", TOPIC, "example-group", 1)
        self.assertFalse(self.consumer.committed)
        self.assertTrue(self.consumer.closed)


if __name__ == "__main__":
    unittest.main()
