#!/usr/bin/env python3
"""G2 simulator for Tomato Dispatch: 200 orders + 100 moving riders.

Uses only the Python standard library. Requires the target server to run with
EVAL_ENABLED=true and the matching PAYMENT_WEBHOOK_SECRET.

Example:
    python scripts/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import http.client
import json
import random
import threading
import time
import urllib.parse
import uuid


class ApiClient:
    """Thread-safe API client using one persistent HTTP connection per thread."""

    def __init__(self, base_url: str, timeout: float = 20.0):
        self.base_url = base_url.rstrip("/")
        parsed = urllib.parse.urlsplit(self.base_url)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError(f"Unsupported base URL: {base_url}")
        self.scheme = parsed.scheme
        self.host = parsed.hostname
        self.port = parsed.port or (443 if self.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        self.timeout = timeout
        self._local = threading.local()

    def _connection(self):
        conn = getattr(self._local, "conn", None)
        if conn is None:
            conn_cls = (
                http.client.HTTPSConnection
                if self.scheme == "https"
                else http.client.HTTPConnection
            )
            conn = conn_cls(self.host, self.port, timeout=self.timeout)
            self._local.conn = conn
        return conn

    def _reset_connection(self):
        conn = getattr(self._local, "conn", None)
        if conn is not None:
            try:
                conn.close()
            except OSError:
                pass
        self._local.conn = None

    def request(self, method: str, path: str, body=None, token=None, headers=None):
        hdrs = dict(headers or {})
        data = None
        if body is not None:
            if isinstance(body, (bytes, bytearray)):
                data = bytes(body)
            else:
                data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        if token:
            hdrs["Authorization"] = f"Bearer {token}"
        hdrs.setdefault("Connection", "keep-alive")
        target = f"{self.base_path}{path}"

        last_error = None
        for attempt in range(3):
            conn = self._connection()
            try:
                conn.request(method, target, body=data, headers=hdrs)
                response = conn.getresponse()
                raw = response.read().decode("utf-8")
                status = response.status
                if response.will_close:
                    self._reset_connection()
                return status, json.loads(raw) if raw else {}
            except (OSError, http.client.HTTPException) as exc:
                last_error = exc
                self._reset_connection()
                if attempt < 2:
                    time.sleep(0.2 * (attempt + 1))
        raise RuntimeError(
            f"{method} {path} failed after 3 attempts: {type(last_error).__name__}: {last_error}"
        )


def sign_webhook(secret: str, raw_body: bytes) -> str:
    ts = int(time.time())
    payload = f"{ts}.".encode("utf-8") + raw_body
    sig = hmac.new(secret.encode("utf-8"), payload, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="Simulate Tomato orders and moving riders.")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=5)
    parser.add_argument("--customers", type=int, default=20)
    parser.add_argument("--rider-capacity", type=int, default=3)
    parser.add_argument("--lat", type=float, default=12.9716)
    parser.add_argument("--lng", type=float, default=77.5946)
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    parser.add_argument("--concurrency", type=int, default=16)
    parser.add_argument("--poll-interval", type=float, default=0.5)
    parser.add_argument(
        "--rider-concurrency",
        type=int,
        default=0,
        help="Max rider threads (0 = one per rider, so all riders move concurrently)",
    )
    args = parser.parse_args()

    api = ApiClient(args.base_url)
    print(f"Bootstrapping {args.riders} riders, {args.restaurants} restaurants, {args.customers} customers...")
    status, actors = api.request(
        "POST",
        "/api/eval/actors",
        {
            "riders": args.riders,
            "restaurants": args.restaurants,
            "customers": args.customers,
            "near": {"lat": args.lat, "lng": args.lng},
            "rider_capacity": args.rider_capacity,
        },
    )
    if status != 200:
        raise SystemExit(f"Failed to create eval actors ({status}): {actors}")

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    rider_by_id = {r["id"]: r for r in riders}
    rider_pos = {
        r["id"]: [
            args.lat + random.uniform(-0.008, 0.008),
            args.lng + random.uniform(-0.008, 0.008),
        ]
        for r in riders
    }

    lock = threading.Lock()
    stats = {
        "created": 0,
        "paid": 0,
        "ready": 0,
        "accepted": 0,
        "delivered": 0,
        "errors": 0,
    }
    order_targets = {}
    assigned_orders = {}
    active_riders = set()
    duplicate_assignments = []
    stop_event = threading.Event()

    def move_and_accept(rider):
        rid = rider["id"]
        token = rider["token"]
        time.sleep(random.uniform(0, args.poll_interval))
        while not stop_event.is_set():
            lat, lng = rider_pos[rid]
            lat += random.uniform(-0.0007, 0.0007)
            lng += random.uniform(-0.0007, 0.0007)
            rider_pos[rid] = [lat, lng]
            ping_code, _ = api.request(
                "POST", f"/api/riders/{rid}/location", {"lat": lat, "lng": lng}, token=token
            )
            if ping_code == 200:
                with lock:
                    active_riders.add(rid)

            code, payload = api.request("GET", f"/api/riders/{rid}/offers", token=token)
            if code == 200:
                for offer in payload.get("offers", []):
                    offer_id = offer["offer_id"]
                    order_id = offer["order_id"]
                    acc_code, acc_payload = api.request(
                        "POST",
                        f"/api/riders/{rid}/offers/{offer_id}/accept",
                        token=token,
                    )
                    accepted_now = acc_code == 200
                    already_accepted = (
                        acc_code == 409
                        and isinstance(acc_payload, dict)
                        and acc_payload.get("code") == "OFFER_ALREADY_ACCEPTED"
                    )
                    if accepted_now or already_accepted:
                        with lock:
                            if order_id not in assigned_orders:
                                stats["accepted"] += 1
                                assigned_orders[order_id] = rid
                            else:
                                duplicate_assignments.append(
                                    {"order_id": order_id, "first_rider": assigned_orders[order_id], "second_rider": rid}
                                )
                        target = order_targets.get(order_id, (args.lat, args.lng))
                        api.request("POST", f"/api/orders/{order_id}/status", {"status": "PICKED_UP"}, token=token)
                        api.request(
                            "POST",
                            f"/api/riders/{rid}/location",
                            {"lat": target[0], "lng": target[1]},
                            token=token,
                        )
                        del_code, _ = api.request(
                            "POST",
                            f"/api/orders/{order_id}/status",
                            {"status": "DELIVERED"},
                            token=token,
                        )
                        if del_code == 200:
                            with lock:
                                stats["delivered"] += 1
            time.sleep(args.poll_interval)

    def place_and_ready(index: int):
        customer = customers[index % len(customers)]
        restaurant = restaurants[index % len(restaurants)]
        lat = args.lat + random.uniform(-0.01, 0.01)
        lng = args.lng + random.uniform(-0.01, 0.01)
        order_body = {
            "restaurantId": restaurant["id"],
            "items": [{"name": "Masala Dosa", "quantity": 2, "unitPrice": 150.00}],
            "dropoffLat": lat,
            "dropoffLng": lng,
        }
        try:
            code, order = api.request(
                "POST",
                "/api/orders",
                order_body,
                token=customer["token"],
                headers={"Idempotency-Key": f"sim-{uuid.uuid4()}"},
            )
            if code != 201:
                with lock:
                    stats["errors"] += 1
                return
            oid = order["id"]
            order_targets[oid] = (lat, lng)
            with lock:
                stats["created"] += 1

            webhook_body = json.dumps(
                {
                    "id": f"evt_{uuid.uuid4()}",
                    "type": "payment.succeeded",
                    "data": {"order_id": oid, "amount": float(order["total"])},
                }
            ).encode("utf-8")
            pay_code, _ = api.request(
                "POST",
                "/api/payments/webhook",
                webhook_body,
                headers={"X-Signature": sign_webhook(args.webhook_secret, webhook_body)},
            )
            if pay_code == 200:
                with lock:
                    stats["paid"] += 1

            acc_code, _ = api.request(
                "POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, token=restaurant["token"]
            )
            ready_code, _ = api.request(
                "POST", f"/api/orders/{oid}/status", {"status": "READY"}, token=restaurant["token"]
            )
            if acc_code == 200 and ready_code == 200:
                with lock:
                    stats["ready"] += 1
            else:
                with lock:
                    stats["errors"] += 1
        except Exception:
            with lock:
                stats["errors"] += 1

    print(f"Starting {args.riders} moving riders and submitting {args.orders} orders...")
    start = time.time()
    rider_workers = args.rider_concurrency if args.rider_concurrency > 0 else args.riders
    rider_pool = concurrent.futures.ThreadPoolExecutor(max_workers=max(1, rider_workers))
    order_pool = concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency)

    rider_futures = [rider_pool.submit(move_and_accept, r) for r in riders]
    order_futures = [order_pool.submit(place_and_ready, i) for i in range(args.orders)]
    concurrent.futures.wait(order_futures)

    # Wait up to 90s for all ready orders to be delivered
    wait_deadline = time.time() + 90
    while time.time() < wait_deadline:
        with lock:
            if stats["delivered"] >= stats["ready"]:
                break
        time.sleep(1.0)

    stop_event.set()
    rider_pool.shutdown(wait=True, cancel_futures=True)
    order_pool.shutdown(wait=True)

    thread_errors = []
    for future in rider_futures:
        exc = future.exception()
        if exc is not None:
            thread_errors.append(f"{type(exc).__name__}: {exc}")

    with lock:
        stats["riders_active"] = len(active_riders)
        stats["unique_orders_assigned"] = len(assigned_orders)
        stats["errors"] += len(thread_errors)
        final_stats = dict(stats)

    elapsed = time.time() - start
    print(f"Simulation finished in {elapsed:.1f}s")
    print(json.dumps(final_stats, indent=2))

    failures = []
    if thread_errors:
        failures.append(f"rider thread errors: {thread_errors[:3]}")
    if duplicate_assignments:
        failures.append(f"double assignments detected: {duplicate_assignments[:3]}")
    if len(assigned_orders) != stats["accepted"]:
        failures.append(
            f"accepted offers ({stats['accepted']}) != unique assigned orders ({len(assigned_orders)})"
        )
    if active_riders and len(active_riders) != args.riders:
        failures.append(f"only {len(active_riders)}/{args.riders} riders were active")
    if not active_riders:
        failures.append("no rider pinged the server")
    if stats["errors"] != 0:
        failures.append(f"{stats['errors']} request/rider errors occurred")
    if stats["created"] != args.orders:
        failures.append(f"created {stats['created']}/{args.orders} orders")
    if stats["paid"] != stats["created"]:
        failures.append(f"paid {stats['paid']}/{stats['created']} orders")
    if stats["ready"] != args.orders:
        failures.append(f"ready {stats['ready']}/{args.orders} orders")
    if stats["delivered"] != stats["ready"]:
        failures.append(f"delivered {stats['delivered']}/{stats['ready']} ready orders")
    if stats["accepted"] != stats["delivered"]:
        failures.append(f"accepted {stats['accepted']} offers but delivered {stats['delivered']} orders")

    if failures:
        print("SIMULATION FAILED:")
        for failure in failures:
            print(f" - {failure}")
        raise SystemExit(1)
    print(f"OK: {stats['delivered']} orders delivered by {len(active_riders)} riders with zero double assignments.")


if __name__ == "__main__":
    main()
