#!/usr/bin/env python3
"""Restore only the on/off switches for the nine branches' 2026-11-08 catalog."""
import argparse
from collections import Counter
from datetime import datetime, timezone
from getpass import getpass
from pathlib import Path
import runpy
import sys
from urllib.parse import quote
from uuid import uuid4

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
INIT = runpy.run_path(str(HERE / "initialize-client-services.py"))
BASE = "https://mp-admin.hetuonian.cn"
DATASET = ROOT / "initial-data/client-services-20261108/services.json"


def source_data():
    data = INIT["load_dataset"](DATASET)
    counts = Counter(item["enabled"] for store in data["stores"] for item in store["items"])
    if data["datasetId"] != "client-services-20261108" or len(data["stores"]) != 9 or counts != {True: 126, False: 9}:
        raise ValueError("Unexpected source dataset; no changes made.")
    return data


def service_path(store, admin=True):
    return ("/api/admin" if admin else "/api") + "/stores/" + quote(store, safe="") + "/services"


def build_plan(api, data):
    me = api.get("/api/admin/me")
    if not me.get("hq") or not {"services:read", "services:write"}.issubset(me.get("permissions", [])):
        raise ValueError("A headquarters account with service read/write permission is required.")
    branches = INIT["resolve_stores"](data["stores"], api.get("/api/admin/stores"))
    templates = {item["id"]: item for item in data["services"]}
    plan = []
    for branch in branches:
        sid, source = branch["id"], branch["source"]
        if sid != source["id"] or branch["before"].get("catalogMode") != "INDEPENDENT" or branch["before"].get("enabled") is not True:
            raise ValueError(f"Store ID, catalog mode or public status does not match expectations: {source['name']}")
        existing = api.get(service_path(sid))
        if len({item["id"] for item in existing}) != len(existing):
            raise ValueError(f"Duplicate catalog IDs: {source['name']}")
        seen = set()
        items = []
        for item in source["items"]:
            match = INIT["match_item"](templates[item["serviceId"]], item, existing)
            if not match or match["id"] in seen:
                raise ValueError(f"Missing or conflicting historical item: {source['name']} / {item['name']}")
            # An English-only match is insufficient for a production status change.
            if INIT["normalize"](match["name"]) != INIT["normalize"](item["name"]):
                raise ValueError(f"Name differs from the original catalog: {source['name']} / {item['name']} -> {match['name']}")
            if (type(match.get("enabled")) is not bool or type(match.get("version")) is not int
                    or match["version"] < 1 or match.get("brandEnabled") is not True):
                raise ValueError(f"Unexpected status/version: {source['name']} / {item['name']}")
            seen.add(match["id"])
            items.append({"id": match["id"], "name": item["name"], "version": match["version"],
                          "before": match["enabled"], "desired": item["enabled"]})
        plan.append({"storeId": sid, "name": source["name"], "catalogBefore": existing, "items": items})
    return plan


def switches(plan, desired):
    return [{"storeId": branch["storeId"], "id": item["id"], "version": item["version"]}
            for branch in plan for item in branch["items"]
            if item["desired"] == desired and item["before"] != desired]


def verify(api, plan):
    catalog = {}
    for branch in plan:
        sid = branch["storeId"]
        after = {item["id"]: item for item in api.get(service_path(sid))}
        visible = {item["id"] for item in api.get(service_path(sid, admin=False))}
        before = {item["id"]: item for item in branch["catalogBefore"]}
        if set(after) != set(before):
            raise ValueError(f"Concurrent change in catalog membership: {branch['name']}")
        expected_statuses = {item["id"]: item["desired"] for item in branch["items"]}
        expected_visible = {item_id for item_id, previous in before.items()
                            if expected_statuses.get(item_id, previous["enabled"])}
        if expected_visible != visible:
            raise ValueError(f"Public catalog statuses do not match: {branch['name']}")
        for item_id, previous in before.items():
            desired = expected_statuses.get(item_id, previous["enabled"])
            expected = {**previous, "enabled": desired,
                        "version": previous["version"] + int(desired != previous["enabled"])}
            if after[item_id] != expected:
                raise ValueError(f"Admin/public verification mismatch: {branch['name']} / {previous['name']} ({item_id})")
        catalog[sid] = list(after.values())
    return catalog


def write_and_verify(api, plan, folder):
    # Use one version-checked transaction for each state, never a full import.
    folder.mkdir(mode=0o700, parents=True, exist_ok=False)
    write_json = INIT["write_json"]
    write_json(folder / "before.json", plan)
    completed = []
    for enabled in (False, True):
        targets = switches(plan, enabled)
        if not targets:
            continue
        response = api.request("PUT", "/api/admin/services/status", {"enabled": enabled, "items": targets})
        actual = {(item["storeId"], item["id"]) for item in response.get("items", [])
                  if item.get("enabled") is enabled}
        if response.get("total") != len(targets) or actual != {(item["storeId"], item["id"]) for item in targets}:
            raise ValueError("Unexpected batch response; check current state before retrying.")
        completed.append({"enabled": enabled, "count": len(targets)})
        write_json(folder / "completed.json", completed)
    write_json(folder / "verified-after.json", verify(api, plan))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default=BASE, help="API origin (HTTPS, or loopback for a local deployment)")
    parser.add_argument("--username", default="admin")
    parser.add_argument("--apply", action="store_true", help="Ask for confirmation and apply the previewed changes")
    args = parser.parse_args()
    data = source_data()
    api = INIT["Api"](args.base)
    if not sys.stdin.isatty():
        raise ValueError("Run in an interactive terminal so the password is not echoed.")
    password = getpass("Headquarters password (hidden): ")
    if not password:
        raise ValueError("A headquarters password is required.")
    try:
        api.token = api.request("POST", "/api/admin/login", {"username": args.username, "password": password})["token"]
    finally:
        del password
    plan = build_plan(api, data)
    for branch in plan:
        counts = Counter((item["before"], item["desired"]) for item in branch["items"])
        print(f"{branch['name']}: 上架 {counts[(False, True)]} / 下架 {counts[(True, False)]} /"
              f" 保持 {counts[(True, True)] + counts[(False, False)]}")
        for item in branch["items"]:
            if item["before"] != item["desired"]:
                print(f"  {'上架' if item['desired'] else '下架'} {item['name']} ({item['id']})")
    on, off = len(switches(plan, True)), len(switches(plan, False))
    print(f"9 家门店 / 135 条历史品项：拟上架 {on}，拟下架 {off}，其他状态不变。")
    if not args.apply:
        print("预览完成，未写入。确认无误后加 --apply 执行。")
        return
    if not (on or off):
        verify(api, plan)
        print("线上已与历史开关一致，未写入。")
        return
    if input("仅更新以上项目的上下架状态。请输入 RESTORE 确认：").strip() != "RESTORE":
        print("已取消，未写入。")
        return
    folder = ROOT / "backups" / "client-service-status" / (
        datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ") + "-" + uuid4().hex[:8])
    print(f"本次备份目录：{folder}", flush=True)
    try:
        write_and_verify(api, plan, folder)
    except Exception:
        print("未完成最终核验。请先重新运行预览确认实际状态，不要使用原初始化包。", file=sys.stderr)
        raise
    print(f"已核验：恢复 {on} 条上架、{off} 条下架；135 条历史品项及九店其他品项的非状态字段未改动。")


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit("操作已中断，请重新预览确认当前状态。")
    except (ValueError, RuntimeError, OSError, KeyError) as error:
        sys.exit(str(error))
