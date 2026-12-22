"""Run the local JMeter driver and calculate M4.2 results from its original JTL."""
import argparse
from collections import Counter
import csv
import gzip
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import time


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def drive(directory, java, jmeter, plan=None, jmx=None):
    import psutil

    plan = Path(plan).resolve() if plan else Path(__file__).resolve().parent
    config = read_json(directory / "params.json")
    properties = {
        **config["jmeter"],
        "scriptDir": plan.as_posix(),
        "sample_variables": "anchorMs,targetSession,requestId,businessOutcome,businessCode,orderNo",
        "sampleresult.timestamp.start": "true",
        "jmeter.save.saveservice.output_format": "csv",
        "jmeter.save.saveservice.timestamp_format": "ms",
        "jmeter.save.saveservice.print_field_names": "true",
        "jmeter.save.saveservice.url": "false",
        "jmeter.save.saveservice.response_data": "false",
        "jmeter.save.saveservice.samplerData": "false",
        "httpclient4.retrycount": "0",
    }
    args = [
        str(java), "-Xms256m", "-Xmx768m", "-jar", str(jmeter), "-n",
        "-t", str(jmx or (plan / "performance.jmx")), "-l", "samples.jtl", "-j", "jmeter.log",
        *(f"-J{k}={v}" for k, v in properties.items()),
    ]
    write_json(directory / "jmeter-command.json", args)
    timeout = config["jmeter"]["durationSeconds"] + 40
    create_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    cpu_count = psutil.cpu_count()
    with (directory / "driver.log").open("wb") as output:
        driver = subprocess.Popen(
            args, cwd=directory, stdout=output, stderr=subprocess.STDOUT, creationflags=create_flags
        )
        samples = []
        try:
            driver_process = psutil.Process(driver.pid)
            backend_process = psutil.Process(config["serverPid"])
            mysql_process = psutil.Process(config["mysqlPid"])
            processes = (("driver", driver_process), ("backend", backend_process), ("mysql", mysql_process))
            for _, proc in processes:
                proc.cpu_percent()
            psutil.cpu_percent()
            stop_at = time.monotonic() + timeout
            while driver.poll() is None:
                if time.monotonic() > stop_at:
                    raise RuntimeError("JMeter exceeded its time limit")
                time.sleep(1)
                sample = {
                    "epochMs": int(time.time() * 1000),
                    "hostCpuPct": psutil.cpu_percent(),
                    "hostAvailableBytes": psutil.virtual_memory().available,
                }
                for name, proc in processes:
                    try:
                        sample[f"{name}CpuPctOfHost"] = round(proc.cpu_percent() / cpu_count, 2)
                        sample[f"{name}RssBytes"] = proc.memory_info().rss
                    except psutil.NoSuchProcess:
                        if name != "driver":
                            raise
                samples.append(sample)
            if driver.returncode:
                raise RuntimeError(f"JMeter exited with code {driver.returncode}")
        finally:
            if driver.poll() is None:
                driver.kill()
                driver.wait(timeout=10)
            write_json(directory / "resources.json", samples)


def read_samples(path):
    open_file = gzip.open if path.suffix == ".gz" else open
    with open_file(path, "rt", newline="", encoding="utf-8-sig") as handle:
        return list(csv.DictReader(handle))


def metrics(rows, length):
    outcomes = Counter(row["businessOutcome"] for row in rows)
    failures = Counter(row["businessCode"] for row in rows if row["businessOutcome"] != "SUCCESS")
    elapsed = sorted(int(row["elapsed"]) for row in rows if row["businessOutcome"] == "SUCCESS")
    unexpected = outcomes["SYSTEM_ERROR"] + outcomes["AUTH_ERROR"]
    return {
        "attempts": len(rows),
        "successes": len(elapsed),
        "p95Millis": elapsed[math.ceil(0.95 * len(elapsed)) - 1] if elapsed else None,
        "successfulRequestsPerSecond": round(len(elapsed) / length, 4),
        "unexpectedErrors": unexpected,
        "unexpectedErrorRatePct": round(100 * unexpected / len(rows), 6) if rows else None,
        "businessRejections": outcomes["BUSINESS_REJECTION"],
        "authenticatedRequestFailures": outcomes["AUTH_ERROR"],
        "failureCodes": dict(failures),
    }


def assess(directory):
    config = read_json(directory / "params.json")
    path = directory / "samples.jtl"
    rows = read_samples(path)
    if not rows:
        raise RuntimeError("No JMeter samples")
    fields = {"timeStamp", "elapsed", "responseCode", "threadName", "anchorMs",
              "targetSession", "requestId", "businessOutcome", "businessCode", "orderNo"}
    if not fields <= rows[0].keys():
        raise RuntimeError("Missing JTL columns")
    categories = {"SUCCESS", "SYSTEM_ERROR", "AUTH_ERROR", "BUSINESS_REJECTION"}
    if {r["businessOutcome"] for r in rows} - categories:
        raise RuntimeError("Missing or invalid response classifier output")
    anchors = {int(r["anchorMs"]) for r in rows}
    if len(anchors) != 1:
        raise RuntimeError("Multiple run anchors")
    anchor = anchors.pop()
    start = anchor + config["warmupSeconds"] * 1000
    length = config["sampleSeconds"]
    end = start + length * 1000
    timing = [(int(r["timeStamp"]), r) for r in rows]
    formal = [r for t, r in timing if start <= t < end]
    warmup = [r for t, r in timing if anchor <= t < start]
    tail = [r for t, r in timing if end <= t]
    threads = config["jmeter"]["threads"]
    formal_threads = Counter(r["threadName"] for r in formal)
    observed_through_end = {r["threadName"] for t, r in timing if t >= end}
    issues = []
    if not warmup or not tail or len(formal_threads) != threads or observed_through_end != set(formal_threads):
        issues.append("incomplete sample window or thread coverage")
    if any(t < anchor for t, _ in timing):
        issues.append("sample timestamp precedes the run anchor")
    if any(r["businessOutcome"] in {"AUTH_ERROR", "BUSINESS_REJECTION"} for r in rows):
        issues.append("authentication failure or business rejection in a prequalified workload")

    after = read_json(directory / "after.json")
    initial = read_json(directory / "initial.json")
    verifies = {"scenario": config["jmeter"]["scenario"], "matchedOrderReceipts": 0}
    if verifies["scenario"] == "booking":
        with (directory / "booking-ledger.tsv").open(newline="", encoding="utf-8-sig") as ledger:
            persisted = list(csv.DictReader(ledger, delimiter="\t"))
        by_request = {r["requestId"]: r for r in rows}
        good = {r["requestId"]: r["orderNo"] for r in rows if r["businessOutcome"] == "SUCCESS"}
        db = {r["requestId"]: r["orderNo"] for r in persisted}
        if len(by_request) != len(rows) or "" in by_request:
            issues.append("non-unique or missing submitted request IDs")
        if len(db) != len(persisted) or db != good:
            issues.append("successful JTL receipts and persisted orders differ")
        if any(r["reservationEvents"] != "1" or r["status"] != "PENDING_PAYMENT" or r["quantity"] != "1"
               for r in persisted):
            issues.append("invalid persisted order or reservation events")
        if (after["orders"] != len(persisted) or after["reservationEvents"] != len(persisted)
                or after["reserved"] != len(persisted) or after["sold"] != 0
                or after["available"] != initial["available"] - len(persisted)):
            issues.append("post-run database totals or quota delta differ")
        verifies.update(
            matchedOrderReceipts=len(good.keys() & db.keys()),
            sampledOrdersMatched=sum(db.get(r["requestId"]) == r["orderNo"]
                                     for r in formal if r["businessOutcome"] == "SUCCESS"),
            submittedIds=len(by_request), databaseOrders=len(db),
        )
    elif initial != after:
        issues.append("read-only scenario changed initial database counts or quotas")
    elif {r["targetSession"] for r in formal} != set(config["jmeter"]["querySessions"].split(",")):
        issues.append("formal queries did not cover the three seeded sessions")

    if not initial["capacity"] == initial["available"] or initial["orders"] or initial["reservationEvents"]:
        issues.append("initial booking slot was not at its reset state")
    if after["capacity"] != after["available"] + after["reserved"] + after["sold"]:
        issues.append("quota conservation failure")

    resources = [r for r in read_json(directory / "resources.json") if start <= r["epochMs"] < end]
    if len(resources) < length // 2 or not all("driverCpuPctOfHost" in r for r in resources):
        issues.append("insufficient driver resource monitoring")
    if resources and (max(r["driverCpuPctOfHost"] for r in resources if "driverCpuPctOfHost" in r) >= 85
                      or min(r["hostAvailableBytes"] for r in resources) < 1024**3):
        issues.append("load driver or system memory exhausted")
    result = {
        **verifies,
        "batch": config["batch"], "runId": config["jmeter"]["runId"],
        "threads": threads, "repeat": config["repeat"],
        "anchorEpochMs": anchor, "formalWindow": [start, end], "windowSeconds": length,
        "allRequests": len(rows), "warmupRequests": len(warmup), "tailRequests": len(tail),
        "formalThreads": dict(formal_threads),
        "formal": metrics(formal, length),
        "allPhaseOutcomes": dict(Counter(r["businessOutcome"] for r in rows)),
        "initial": initial, "after": after,
        "resourceSamples": len(resources),
        "hostCpuPeakPct": max((r["hostCpuPct"] for r in resources), default=None),
        "driverCpuPeakPctOfHost": max((r["driverCpuPctOfHost"] for r in resources
                                      if "driverCpuPctOfHost" in r), default=None),
        "driverPeakRssBytes": max((r.get("driverRssBytes", 0) for r in resources), default=None),
        "hostMinAvailableBytes": min((r["hostAvailableBytes"] for r in resources), default=None),
        "jtlSha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        "issues": issues,
    }
    write_json(directory / "result.json", result)
    for source in (path, directory / "booking-ledger.tsv"):
        if source.exists():
            with source.open("rb") as handle, source.with_suffix(source.suffix + ".gz").open("wb") as archive:
                with gzip.GzipFile(fileobj=archive, filename="", mode="wb", mtime=0) as compressed:
                    shutil.copyfileobj(handle, compressed)
    if issues:
        raise RuntimeError("; ".join(issues))
    print(json.dumps(result, ensure_ascii=True), flush=True)


def aggregate(directory):
    runs = [read_json(path) for path in sorted(directory.glob("*/result.json"))]
    if not runs or any(r["issues"] for r in runs):
        raise RuntimeError("No verified rounds or a round has unresolved issues")
    groups = {}
    for r in runs:
        groups.setdefault((r["scenario"], r["threads"]), []).append(r)
    results = []
    for (scenario, threads), rounds in sorted(groups.items()):
        count = len(rounds)
        elapsed = sum(r["windowSeconds"] for r in rounds)
        formal = [r["formal"] for r in rounds]
        attempts = sum(f["attempts"] for f in formal)
        successes = sum(f["successes"] for f in formal)
        errors = sum(f["unexpectedErrors"] for f in formal)
        rejections = sum(f["businessRejections"] for f in formal)
        p95 = [f["p95Millis"] for f in formal]
        results.append({
            "scenario": scenario, "threads": threads, "rounds": count,
            "windowSecondsTotal": elapsed, "attempts": attempts, "successes": successes,
            "medianOfRoundP95Millis": statistics.median(p95),
            "minRoundP95Millis": min(p95), "maxRoundP95Millis": max(p95),
            "successfulRequestsPerSecond": round(successes / elapsed, 4),
            "unexpectedErrors": errors, "unexpectedErrorRatePct": round(100 * errors / attempts, 6),
            "businessRejections": rejections,
        })
    write_json(directory / "summary.json", results)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("drive", "assess", "aggregate"))
    parser.add_argument("directory", type=Path)
    parser.add_argument("--java", type=Path)
    parser.add_argument("--jmeter", type=Path)
    args = parser.parse_args()
    directory = args.directory.resolve()
    if args.action == "drive":
        if not args.java or not args.jmeter:
            parser.error("drive requires --java and --jmeter")
        drive(directory, args.java.resolve(), args.jmeter.resolve())
    elif args.action == "assess":
        assess(directory)
    else:
        aggregate(directory)


if __name__ == "__main__":
    main()
