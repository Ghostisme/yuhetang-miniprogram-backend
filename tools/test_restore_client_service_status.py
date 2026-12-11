import copy
import json
from pathlib import Path
import runpy
import tempfile
import unittest

RESTORE = runpy.run_path(str(Path(__file__).with_name("restore-client-service-status-20261108.py")))


class CatalogFixture:
    def __init__(self, data):
        self.stores = [{**{key: store[key] for key in ("id", "name")}, "enabled": True, "catalogMode": "INDEPENDENT"}
                       for store in data["stores"]]
        templates = {item["id"]: item for item in data["services"]}
        self.catalog = {
            store["id"]: [{"id": "svc-" + item["serviceId"], "storeId": store["id"], "name": item["name"],
                           "english": templates[item["serviceId"]]["english"], "source": "STORE",
                           "enabled": store["id"] == "shanghai" and index < 5, "version": 4,
                           "description": "keep current", "priceFen": 12000, "brandEnabled": True}
                          for index, item in enumerate(store["items"])]
            + [{"id": "service-227a55c2", "storeId": store["id"], "name": "三年陈蕲艾条",
                "source": "STORE", "enabled": True, "version": 1, "brandEnabled": True}]
            for store in data["stores"]
        }
        self.requests = []

    def get(self, path):
        if path == "/api/admin/me":
            return {"hq": True, "permissions": ["services:read", "services:write"]}
        if path == "/api/admin/stores":
            return copy.deepcopy(self.stores)
        items = self.catalog[path.split("/")[-2]]
        return copy.deepcopy(items if path.startswith("/api/admin/") else [item for item in items if item["enabled"]])

    def request(self, method, path, payload):
        assert (method, path) == ("PUT", "/api/admin/services/status")
        assert set(payload) == {"enabled", "items"}
        targets = []
        for target in payload["items"]:
            assert set(target) == {"id", "storeId", "version"}
            item = next(item for item in self.catalog[target["storeId"]] if item["id"] == target["id"])
            if item["version"] != target["version"]:
                raise ValueError("stale")
            targets.append(item)
        self.requests.append(copy.deepcopy(payload))
        for item in targets:
            item["enabled"] = payload["enabled"]
            item["version"] += 1
        return {"total": len(targets), "items": copy.deepcopy(targets)}


class RestoreServiceStatusTest(unittest.TestCase):
    def setUp(self):
        self.data = RESTORE["source_data"]()
        self.api = CatalogFixture(self.data)
        self.plan = lambda: RESTORE["build_plan"](self.api, self.data)

    def execute(self, folder, plan):
        RESTORE["write_and_verify"](self.api, plan, folder)

    def test_previews_restores_and_checks_only_changed_switches(self):
        plan = self.plan()
        self.assertEqual(121, len(RESTORE["switches"](plan, True)))
        self.assertEqual(0, len(RESTORE["switches"](plan, False)))
        self.assertEqual([], self.api.requests)
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "backup"
            self.execute(folder, plan)
            self.assertEqual(plan, json.loads((folder / "before.json").read_text(encoding="utf-8")))
            self.assertTrue((folder / "verified-after.json").is_file())
        self.assertEqual(1, len(self.api.requests))
        self.assertEqual(0, len(RESTORE["switches"](self.plan(), True)))
        self.assertEqual(0, len(RESTORE["switches"](self.plan(), False)))
        self.assertTrue(all(item["enabled"] for items in self.api.catalog.values() for item in items if item["id"] == "service-227a55c2"))

    def test_pending_items_are_not_reopened(self):
        branch = next(store for store in self.data["stores"] if any(not item["enabled"] for item in store["items"]))
        entry = next(item for item in branch["items"] if not item["enabled"])
        live = next(item for item in self.api.catalog[branch["id"]] if item["name"] == entry["name"])
        live["enabled"] = True
        self.assertEqual([{"storeId": branch["id"], "id": live["id"], "version": live["version"]}],
                         RESTORE["switches"](self.plan(), False))

    def test_missing_or_ambiguous_catalog_never_writes(self):
        items = self.api.catalog["shanghai"]
        removed = items.pop(0)
        with self.assertRaisesRegex(ValueError, "Missing or conflicting"):
            self.plan()
        items.extend([removed, {**removed, "id": "svc-extra-same-name"}])
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            self.plan()
        self.assertEqual([], self.api.requests)

    def test_stale_version_is_not_retried_or_reimported(self):
        plan = self.plan()
        target = RESTORE["switches"](plan, True)[-1]
        next(item for item in self.api.catalog[target["storeId"]] if item["id"] == target["id"])["version"] += 1
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "backup"
            with self.assertRaisesRegex(ValueError, "stale"):
                self.execute(folder, plan)
            self.assertTrue((folder / "before.json").is_file())
            self.assertFalse((folder / "verified-after.json").exists())
        self.assertEqual([], self.api.requests)


if __name__ == "__main__":
    unittest.main()
