"""Regression checks for the example's delivery and idempotency guarantees."""

import copy
import json
from pathlib import Path
import sys
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
from urllib.error import URLError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from client import ApiError, KramClient
from handlers import execute, order_total
from submit import definition_from_event
from worker import active_workflows, complete, run_assignment


EVENT = json.loads((Path(__file__).resolve().parents[1] / "order-placed.json").read_text())


def assignment():
    definition = definition_from_event(EVENT)
    return {"workflowId": "12345678-1234-5678-9abc-123456789abc",
            "task": definition["tasks"][-1], "executionKey": "receipt/order/visit-1",
            "attempt": 1, "lease": {"token": "test-token"}}


class OrderExampleTest(unittest.TestCase):
    def test_receipt_retry_reuses_effect_but_new_execution_creates_one(self):
        work = assignment()
        with tempfile.TemporaryDirectory() as state:
            first = execute(work, state)
            receipt = Path(first["receiptPath"])
            original = receipt.read_bytes()
            original_time = receipt.stat().st_mtime_ns
            retry = copy.deepcopy(work)
            retry.update(attempt=2, lease={"token": "new-lease"})
            self.assertEqual(first, execute(retry, state))
            self.assertEqual(original, receipt.read_bytes())
            self.assertEqual(original_time, receipt.stat().st_mtime_ns)
            self.assertEqual("49.80", first["total"])
            retry["executionKey"] = "receipt/order/visit-2"
            self.assertNotEqual(first["receiptPath"], execute(retry, state)["receiptPath"])
            self.assertEqual(2, len(list((Path(state) / "receipts").glob("*.json"))))

    def test_invalid_prices_and_quantities_are_rejected_before_submit(self):
        for field, bad_value in (("unitPrice", "NaN"), ("unitPrice", "Infinity"),
                                 ("unitPrice", "-1"), ("unitPrice", "1.001"),
                                 ("quantity", True), ("quantity", 0), ("quantity", "2")):
            with self.subTest(field=field, value=bad_value):
                event = copy.deepcopy(EVENT)
                event["data"]["items"][0][field] = bad_value
                with self.assertRaises(ValueError):
                    definition_from_event(event)

    def test_price_uses_decimal_arithmetic(self):
        order = copy.deepcopy(EVENT["data"])
        order["items"] = [{"sku": "small", "quantity": 3, "unitPrice": "0.10"}]
        self.assertEqual("0.30", order_total(order))


class WorkerProtocolTest(unittest.TestCase):
    @patch("worker.time.sleep")
    def test_ambiguous_completion_retries_exact_receipt(self, _sleep):
        client = Mock()
        client.request.side_effect = [URLError("reply lost"), None]
        work = assignment()
        complete(client, work, 7, {"total": "49.80"})
        calls = client.request.call_args_list
        self.assertEqual(2, len(calls))
        self.assertEqual(calls[0], calls[1])
        self.assertEqual(7, calls[0].args[2]["generation"])
        self.assertEqual("test-token", calls[0].args[2]["token"])
        self.assertIn("receipt%2Forder/complete", calls[0].args[1])

    def test_fenced_completion_is_not_retried(self):
        for status in (401, 403, 409):
            with self.subTest(status=status):
                client = Mock()
                client.request.side_effect = ApiError(status, "POST", "/complete")
                with self.assertRaises(ApiError):
                    complete(client, assignment(), 7, {})
                client.request.assert_called_once()

    @patch("worker.time.sleep")
    def test_failed_completion_is_never_reported_as_handler_failure(self, _sleep):
        client, heartbeat = Mock(), Mock()
        heartbeat.lock = threading.Lock()
        client.request.side_effect = [None, URLError("offline"), URLError("offline"), URLError("offline")]
        with tempfile.TemporaryDirectory() as state:
            with self.assertRaises(URLError):
                run_assignment(client, assignment(), 1, heartbeat, state)
        self.assertEqual(4, client.request.call_count)
        self.assertTrue(all(not call.args[1].endswith("/fail") for call in client.request.call_args_list))

    def test_active_workflow_scan_uses_keyset_pages(self):
        client = Mock()
        client.request.side_effect = [[{"id": "first"}, {"id": "second"}], [{"id": "third"}], []]
        self.assertEqual(["first", "second", "third"], list(active_workflows(client)))
        self.assertEqual("/workflows?limit=100&after=second", client.request.call_args_list[1].args[1])
        self.assertEqual("/workflows?limit=100&after=third", client.request.call_args_list[2].args[1])

    def test_remote_plaintext_and_credential_urls_are_rejected(self):
        for url in ("http://example.com", "https://user:password@example.com", "https://example.com/path"):
            with self.subTest(url=url), self.assertRaises(ValueError):
                KramClient(url, "unused-token")


if __name__ == "__main__":
    unittest.main()
