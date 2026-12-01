"""Example business logic: validate an order, price it, and persist a receipt."""

from decimal import Decimal, InvalidOperation
import hashlib
import json
import os
from pathlib import Path
import tempfile


def order_total(order):
    if not isinstance(order, dict):
        raise ValueError("Order must be an object")
    for field in ("orderId", "customerEmail", "currency"):
        if not isinstance(order.get(field), str) or not order[field].strip():
            raise ValueError(f"Order requires {field}")
    if "@" not in order["customerEmail"]:
        raise ValueError("Order requires a customer email address")
    if order["currency"] != "USD":
        raise ValueError("This sample prices USD orders only")
    items = order.get("items")
    if not isinstance(items, list) or not items or len(items) > 100:
        raise ValueError("Order requires 1..100 line items")
    total = Decimal("0.00")
    for item in items:
        if not isinstance(item, dict) or not isinstance(item.get("sku"), str) or not item["sku"]:
            raise ValueError("Each item requires a SKU")
        quantity = item.get("quantity")
        if type(quantity) is not int or not 1 <= quantity <= 10000:
            raise ValueError("Item quantity must be an integer in 1..10000")
        try:
            price = Decimal(item["unitPrice"])
            if not price.is_finite() or not 0 <= price <= Decimal("1000000") or price != price.quantize(Decimal("0.01")):
                raise ValueError("Item price must be a nonnegative amount with at most two decimal places")
        except (InvalidOperation, KeyError, TypeError):
            raise ValueError("Item unitPrice must be a decimal amount") from None
        total += price * quantity
    return format(total, ".2f")


def execute(assignment, state_dir):
    task = assignment["task"]
    inputs = task["input"]
    order = {key: inputs[key] for key in ("orderId", "customerEmail", "currency")}
    order["items"] = json.loads(inputs["items"])
    total = order_total(order)
    common = {"orderId": order["orderId"], "currency": order["currency"], "total": total}
    if task["type"] == "python.validate-order":
        return {"orderId": order["orderId"], "valid": "true"}
    if task["type"] == "python.price-order":
        return common
    if task["type"] != "python.write-receipt":
        raise ValueError(f"Unknown handler type: {task['type']}")

    # Kram retries keep executionKey; a loop revisit/replay has a new key.
    key = f"{assignment['workflowId']}/{assignment['executionKey']}"
    receipt = {**common, "customerEmail": order["customerEmail"], "idempotencyKey": key}
    directory = Path(state_dir) / "receipts"
    directory.mkdir(parents=True, exist_ok=True)
    destination = directory / (hashlib.sha256(key.encode("utf-8")).hexdigest() + ".json")
    if destination.exists():
        if json.loads(destination.read_text(encoding="utf-8")) != receipt:
            raise ValueError("Existing receipt disagrees with this execution")
    else:
        # Atomic replacement leaves a complete, deterministic receipt even if the
        # process dies before reporting completion. A retry reuses the same file.
        fd, temporary = tempfile.mkstemp(prefix=".receipt-", dir=directory)
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as output:
                json.dump(receipt, output, indent=2)
                output.write("\n")
                output.flush()
                os.fsync(output.fileno())
            os.replace(temporary, destination)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)
    return {**common, "receiptPath": str(destination.resolve())}


HANDLER_TYPES = ["python.validate-order", "python.price-order", "python.write-receipt"]
