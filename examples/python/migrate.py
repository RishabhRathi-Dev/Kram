"""Publish workflow revisions or migrate an older instance to a published revision."""

import argparse
import json
from pathlib import Path
import sys

from client import ApiError, add_connection_arguments, client_from_args, path_segment


def migrate(client, definition, migration=None, publish=False, keep_existing=False):
    if publish and migration is None:
        raise ValueError("Publishing requires an explicit reviewed --migration file")
    path = f"/definitions/{path_segment(definition['name'])}/versions"
    request = {"definition": definition}
    if keep_existing:
        request["mode"] = "KEEP_EXISTING"
    if migration is not None:
        request["migration"] = migration
    preview = client.request("POST", path + "/preview", request)
    if not publish or not preview["migratable"]:
        return preview
    # Publication revalidates all instances; the preview does not reserve their state.
    result = client.request("POST", path, request)
    return {"published": True, "definition": result, "preview": preview}


def migrate_instance(client, workflow, migration=None, target_revision=0, apply=False, expected_version=None):
    if apply and (target_revision < 1 or expected_version is None or expected_version < 0):
        raise ValueError("Applying requires --target-revision and --expected-version from the reviewed preview")
    path = f"/workflows/{path_segment(workflow)}"
    request = {"targetRevision": target_revision}
    if migration is not None:
        request["migration"] = migration
    preview = client.request("POST", path + "/migration/preview", request)
    if not apply or not preview["migratable"]:
        return preview
    if preview["instances"][0]["version"] != expected_version:
        raise ValueError("Instance changed since review; preview again before applying")
    # Never substitute a newer revision or a refreshed version for the user's reviewed values.
    request["expectedVersion"] = expected_version
    result = client.request("POST", path + "/migrate", request)
    return {"migrated": True, "workflow": result, "preview": preview}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    add_connection_arguments(parser)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--definition", type=Path, help="Successor workflow definition JSON")
    source.add_argument("--workflow", help="Existing instance UUID to preview or migrate")
    parser.add_argument("--migration", type=Path, help="Reviewed migration plan JSON (nodes and resumeAt)")
    parser.add_argument("--plan-out", type=Path, help="Save the suggested/evaluated mapping for review; refuses overwrite")
    parser.add_argument("--publish", action="store_true", help="Publish the explicit plan after a successful preview")
    parser.add_argument("--keep-existing", action="store_true", help="Publish for new instances without moving existing ones")
    parser.add_argument("--target-revision", type=int, default=0, help="Instance target revision; defaults to latest when previewing")
    parser.add_argument("--expected-version", type=int, help="Instance concurrency version from the reviewed preview")
    parser.add_argument("--apply", action="store_true", help="Migrate the instance using the reviewed target and version")
    args = parser.parse_args(argv)
    if args.publish and args.migration is None:
        parser.error("--publish requires an explicit reviewed --migration file")
    if args.publish and args.plan_out:
        parser.error("--plan-out is for previewing; omit it when publishing")
    if args.workflow and (args.publish or args.plan_out or args.keep_existing):
        parser.error("--publish, --plan-out, and --keep-existing require --definition")
    if args.definition and (args.apply or args.target_revision != 0 or args.expected_version is not None):
        parser.error("--apply, --target-revision, and --expected-version require --workflow")
    if args.target_revision < 0:
        parser.error("--target-revision must be zero (latest) or positive")
    try:
        migration = json.loads(args.migration.read_text(encoding="utf-8-sig")) if args.migration else None
        if args.workflow:
            result = migrate_instance(client_from_args(args), args.workflow, migration,
                                      args.target_revision, args.apply, args.expected_version)
        else:
            definition = json.loads(args.definition.read_text(encoding="utf-8-sig"))
            result = migrate(client_from_args(args), definition, migration, args.publish, args.keep_existing)
        if args.plan_out:
            with args.plan_out.open("x", encoding="utf-8") as output:
                json.dump(result["migration"], output, indent=2)
                output.write("\n")
        print(json.dumps(result, indent=2))
        return 0 if result.get("published") or result.get("migrated") or result["migratable"] else 2
    except (ApiError, OSError, ValueError, KeyError, TypeError) as error:
        print(str(error), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
