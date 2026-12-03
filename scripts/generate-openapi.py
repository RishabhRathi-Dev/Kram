"""Assemble the OpenAPI document served by Kram's Swagger UI."""

import argparse
import json
from pathlib import Path
from urllib.parse import unquote


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "docs" / "openapi"
OUTPUT = ROOT / "kram-server" / "src" / "main" / "resources" / "openapi.json"
METHODS = {"get", "put", "post", "delete", "options", "head", "patch", "trace"}


def unique_keys(pairs: list[tuple[str, object]]) -> dict:
    data = {}
    for key, value in pairs:
        if key in data:
            raise ValueError(f"Duplicate JSON key: {key}")
        data[key] = value
    return data


def read_object(path: Path) -> dict:
    try:
        data = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_keys)
        if not isinstance(data, dict):
            raise ValueError("Expected a JSON object")
        return data
    except (OSError, ValueError) as error:
        raise ValueError(f"{path}: {error}") from error


def check_references(value: object, document: dict) -> None:
    if isinstance(value, dict):
        if "$ref" in value:
            reference = value["$ref"]
            if not isinstance(reference, str) or not reference.startswith("#/"):
                raise ValueError(f"Swagger UI requires a bundled reference: {reference}")
            target = document
            for token in unquote(reference[2:]).split("/"):
                key = token.replace("~1", "/").replace("~0", "~")
                if not isinstance(target, dict) or key not in target:
                    raise ValueError(f"Unresolved OpenAPI reference: {reference}")
                target = target[key]
        for child in value.values():
            check_references(child, document)
    elif isinstance(value, list):
        for child in value:
            check_references(child, document)


def assemble() -> tuple[dict, int]:
    metadata = read_object(SOURCE / "metadata.json")
    paths = read_object(SOURCE / "paths.json")
    components = read_object(SOURCE / "components.json")
    if "paths" in metadata or "components" in metadata:
        raise ValueError("Keep paths and components in their own source files")
    if metadata.get("openapi") != "3.0.3" or not isinstance(metadata.get("info"), dict):
        raise ValueError("Expected OpenAPI 3.0.3 metadata with API information")
    if [server["url"] for server in metadata["servers"]] != ["/"]:
        raise ValueError("The documented server must be the same origin as Swagger UI")

    operations = set()
    for path, item in paths.items():
        if not path.startswith("/") or not isinstance(item, dict):
            raise ValueError(f"Invalid OpenAPI path: {path}")
        for method in METHODS.intersection(item):
            operation = item[method]
            identifier = operation.get("operationId") if isinstance(operation, dict) else None
            if not isinstance(identifier, str) or not identifier or identifier in operations:
                raise ValueError(f"Missing or duplicate operationId at {method.upper()} {path}")
            operations.add(identifier)
    if not operations:
        raise ValueError("Expected at least one documented API operation")

    document = {**metadata, "paths": paths, "components": components}
    check_references(document, document)
    return document, len(operations)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=OUTPUT, help="Destination (defaults to the runtime resource)")
    args = parser.parse_args()
    try:
        document, count = assemble()
        output = json.dumps(document, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(output, encoding="utf-8", newline="\n")
    except (OSError, ValueError, TypeError, KeyError) as error:
        parser.exit(1, f"Cannot generate OpenAPI: {error}\n")
    print(f"Generated {args.output} ({count} operations)")


if __name__ == "__main__":
    main()
