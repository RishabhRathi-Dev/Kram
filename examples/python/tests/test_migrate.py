"""Ensure migration previews and blocked plans never publish a revision."""

from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from migrate import migrate, migrate_instance


class FakeClient:
    def __init__(self, allowed=True):
        self.calls = []
        self.allowed = allowed

    def request(self, method, path, body):
        self.calls.append((method, path, body))
        if path.endswith("/preview"):
            return {"migratable": self.allowed, "migration": {"nodes": {}}, "toRevision": 3, "instances": [{"version": 7}]}
        return body.get("definition", {"id": "instance", "revision": 3})


class MigrationTest(unittest.TestCase):
    def test_default_only_previews_and_encodes_the_definition_name(self):
        client = FakeClient()
        result = migrate(client, {"name": "order/placed", "revision": 2})
        self.assertTrue(result["migratable"])
        self.assertEqual(1, len(client.calls))
        self.assertEqual("/definitions/order%2Fplaced/versions/preview", client.calls[0][1])
        self.assertNotIn("migration", client.calls[0][2])

    def test_publish_requires_an_explicit_plan(self):
        client = FakeClient()
        with self.assertRaises(ValueError):
            migrate(client, {"name": "order"}, publish=True)
        self.assertEqual([], client.calls)

    def test_blocked_plan_never_publishes(self):
        client = FakeClient(False)
        result = migrate(client, {"name": "order"}, {"nodes": {}}, publish=True)
        self.assertFalse(result["migratable"])
        self.assertEqual(1, len(client.calls))

    def test_publish_uses_the_exact_reviewed_plan(self):
        client = FakeClient()
        plan = {"nodes": {"old": {"target": "new", "reset": False}}, "resumeAt": "new"}
        result = migrate(client, {"name": "order", "revision": 2}, plan, publish=True)
        self.assertTrue(result["published"])
        self.assertEqual(2, len(client.calls))
        self.assertEqual(client.calls[0][2], client.calls[1][2])
        self.assertEqual(plan, client.calls[1][2]["migration"])

    def test_publication_can_keep_existing_instances(self):
        client = FakeClient()
        migrate(client, {"name": "order", "revision": 3}, {"nodes": {}}, publish=True, keep_existing=True)
        self.assertEqual("KEEP_EXISTING", client.calls[0][2]["mode"])
        self.assertEqual("KEEP_EXISTING", client.calls[1][2]["mode"])

    def test_instance_defaults_to_previewing_saved_route_to_latest(self):
        client = FakeClient()
        result = migrate_instance(client, "old-instance")
        self.assertTrue(result["migratable"])
        self.assertEqual(1, len(client.calls))
        self.assertEqual(("POST", "/workflows/old-instance/migration/preview", {"targetRevision": 0}), client.calls[0])

    def test_applying_requires_reviewed_version_and_target(self):
        client = FakeClient()
        with self.assertRaises(ValueError):
            migrate_instance(client, "old-instance", apply=True)
        self.assertEqual([], client.calls)

    def test_changed_instance_is_not_silently_retargeted(self):
        client = FakeClient()
        with self.assertRaises(ValueError):
            migrate_instance(client, "old-instance", target_revision=3, apply=True, expected_version=6)
        self.assertEqual(1, len(client.calls))

    def test_instance_apply_uses_saved_route_and_exact_reviewed_version(self):
        client = FakeClient()
        result = migrate_instance(client, "old-instance", target_revision=3, apply=True, expected_version=7)
        self.assertTrue(result["migrated"])
        self.assertEqual(("POST", "/workflows/old-instance/migrate", {"targetRevision": 3, "expectedVersion": 7}), client.calls[-1])

    def test_blocked_instance_cannot_be_applied(self):
        client = FakeClient(False)
        result = migrate_instance(client, "old-instance", target_revision=3, apply=True, expected_version=7)
        self.assertFalse(result["migratable"])
        self.assertEqual(1, len(client.calls))


if __name__ == "__main__":
    unittest.main()
