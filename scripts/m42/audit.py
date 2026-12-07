import csv
from collections import Counter, defaultdict
from decimal import Decimal, ROUND_HALF_EVEN
from pathlib import Path
import gzip
import hashlib
import json
import re
import sys

root = Path(sys.argv[1])
formal_dir = root / "正式"
metadata = json.loads((formal_dir / "environment.json").read_text(encoding="utf-8-sig"))
protocol = json.loads((formal_dir / "protocol.json").read_text(encoding="utf-8-sig"))
format_spec = protocol["formal"]
expected = {(mode, threads, repeat)
            for mode in protocol["scenarioOrder"]
            for threads in format_spec["threads"]
            for repeat in range(1, format_spec["repeats"] + 1)}
observed = set()
counts = defaultdict(Counter)
round_p95s = defaultdict(list)
initials = []
all_ids = set()
independent = None
resources = []
raw_sizes = []
for result_path in sorted(formal_dir.glob("*/result.json")):
    folder = result_path.parent
    result = json.loads(result_path.read_text(encoding="utf-8-sig"))
    settings = json.loads((folder / "params.json").read_text(encoding="utf-8-sig"))
    assert settings["baseline"] == metadata["baseline"]
    assert settings["jarSha256"] == metadata["jarSha256"]
    assert settings["testCodeHead"] == metadata["testCodeHead"]
    assert settings["jmeter"]["seed"] == protocol["seed"]
    assert settings["jmeter"]["thinkTimeMillis"] == protocol["thinkTimeMillis"]
    assert settings["jmeter"]["rampSeconds"] == protocol["rampSeconds"]
    assert settings["warmupSeconds"] == format_spec["warmupSeconds"]
    assert settings["sampleSeconds"] == format_spec["sampleSeconds"]
    assert settings["initialTables"] == 0
    assert settings["jmeter"]["durationSeconds"] == (
        format_spec["warmupSeconds"] + format_spec["sampleSeconds"] + protocol["tailSeconds"]
    )
    scenario, threads, repeat = result["scenario"], result["threads"], result["repeat"]
    ident = scenario, threads, repeat
    assert ident not in observed
    observed.add(ident)
    initials.append(result["initial"])
    resources.append((result["hostCpuPeakPct"], result["driverCpuPeakPctOfHost"], result["hostMinAvailableBytes"]))
    assert not result["issues"]

    attempts = errors = rejects = 0
    hist = Counter()
    whole_counts = Counter()
    replies = {}
    sampled_replies = {}
    seen_threads = set()
    tail_threads = set()
    data = gzip.decompress((folder / "samples.jtl.gz").read_bytes())
    raw_sizes.append((len(data), (folder / "samples.jtl.gz").stat().st_size))
    assert hashlib.sha256(data).hexdigest() == result["jtlSha256"]
    reader = csv.DictReader(data.decode("utf-8").splitlines())
    for row in reader:
        anchor = int(row["anchorMs"])
        assert anchor == result["anchorEpochMs"]
        elapsed_since_anchor = int(row["timeStamp"]) - anchor
        warmup = format_spec["warmupSeconds"] * 1000
        duration = format_spec["sampleSeconds"] * 1000
        successful = row["responseCode"] == ("200" if scenario == "query" else "201") and row["success"] == "true"
        if successful:
            assert row["businessOutcome"] == "SUCCESS"
        whole_counts[row["businessOutcome"]] += 1
        if scenario == "booking":
            assert row["requestId"].startswith(settings["jmeter"]["runId"] + "-")
            assert row["requestId"] not in all_ids
            all_ids.add(row["requestId"])
            if successful:
                assert re.fullmatch(r"TB-[A-F0-9]{32}", row["orderNo"])
                replies[row["requestId"]] = row["orderNo"]

        if elapsed_since_anchor >= warmup + duration:
            tail_threads.add(row["threadName"])
            continue
        if elapsed_since_anchor < warmup:
            continue
        seen_threads.add(row["threadName"])
        attempts += 1
        if successful:
            hist[int(row["elapsed"])] += 1
            if scenario == "booking":
                sampled_replies[row["requestId"]] = row["orderNo"]
        elif row["responseCode"] == "409" and row["businessCode"] in {
            "QUOTA_INSUFFICIENT", "SALES_CLOSED", "SALES_CUTOFF", "REQUEST_CONFLICT"
        }:
            rejects += 1
        else:
            errors += 1
    assert len(seen_threads) == threads and seen_threads == tail_threads
    successes = sum(hist.values())
    threshold = (19 * successes + 19) // 20
    accumulated = 0
    for value, amount in sorted(hist.items()):
        accumulated += amount
        if accumulated >= threshold:
            p95 = value
            break

    official = result["formal"]
    throughput = Decimal(successes) / format_spec["sampleSeconds"]
    error_pct = Decimal(100 * errors) / attempts
    assert attempts == official["attempts"]
    assert successes == official["successes"]
    assert p95 == official["p95Millis"]
    assert rejects == official["businessRejections"]
    assert errors == official["unexpectedErrors"]
    assert throughput.quantize(Decimal(".0001"), rounding=ROUND_HALF_EVEN) == Decimal(str(official["successfulRequestsPerSecond"]))
    assert error_pct.quantize(Decimal(".000001"), rounding=ROUND_HALF_EVEN) == Decimal(str(official["unexpectedErrorRatePct"]))
    assert dict(whole_counts) == result["allPhaseOutcomes"]

    if scenario == "booking":
        stored = {}
        with gzip.open(folder / "booking-ledger.tsv.gz", mode="rt", encoding="utf-8-sig") as f:
            for record in csv.DictReader(f, delimiter="\t"):
                assert record["requestId"] not in stored
                assert record["status"] == "PENDING_PAYMENT"
                assert record["quantity"] == "1"
                assert record["reservationEvents"] == "1"
                stored[record["requestId"]] = record["orderNo"]
        assert stored == replies
        assert all(stored[request] == order for request, order in sampled_replies.items())
        after = result["after"]
        assert after["orders"] == after["reserved"] == after["reservationEvents"] == len(stored)
        assert after["available"] == after["capacity"] - len(stored) and not after["sold"]
        counts[scenario, threads]["allPhaseOrders"] += len(stored)
    else:
        assert result["initial"] == result["after"]

    round_p95s[scenario, threads].append(p95)
    bucket = counts[scenario, threads]
    bucket.update(attempts=attempts, successes=successes, errors=errors, rejections=rejects)
    if ident == ("booking", 12, 2):
        independent = {
            "method": "Read compressed CSV independently. Accumulate latency frequencies to find nearest-rank P95.",
            "round": folder.name,
            "runId": result["runId"],
            "sha256UncompressedJtl": result["jtlSha256"],
            "startEpochMsInclusive": result["formalWindow"][0],
            "endEpochMsExclusive": result["formalWindow"][1],
            "windowSeconds": format_spec["sampleSeconds"],
            "requests": attempts,
            "successfulRequests": successes,
            "unexpectedErrors": errors,
            "unexpectedErrorRatePct": float(error_pct),
            "businessRejections": rejects,
            "successfulRequestsPerSecond": float(throughput),
            "p95NearestRank": threshold,
            "p95Millis": p95,
            "countsBelowP95": accumulated - hist[p95],
            "countsAtOrBelowP95": accumulated,
            "bookingOrdersMatchedInWindow": len(sampled_replies),
            "bookingOrdersMatchedAllPhases": len(replies),
        }
assert observed == expected
assert all(state == initials[0] for state in initials)
assert independent
official_groups = json.loads((formal_dir / "summary.json").read_text(encoding="utf-8-sig"))
assert len(official_groups) == len(counts)
for group in official_groups:
    ident = group["scenario"], group["threads"]
    bucket = counts[ident]
    assert group["rounds"] == format_spec["repeats"]
    assert group["attempts"] == bucket["attempts"]
    assert group["successes"] == bucket["successes"]
    assert group["unexpectedErrors"] == bucket["errors"]
    assert group["businessRejections"] == bucket["rejections"]
    recorded_p95s = sorted(round_p95s[ident])
    assert group["medianOfRoundP95Millis"] == recorded_p95s[len(recorded_p95s) // 2]
    assert group["minRoundP95Millis"] == recorded_p95s[0]
    assert group["maxRoundP95Millis"] == recorded_p95s[-1]
    seconds = format_spec["repeats"] * format_spec["sampleSeconds"]
    assert group["windowSecondsTotal"] == seconds
    assert round(bucket["successes"] / seconds, 4) == group["successfulRequestsPerSecond"]
    assert round(100 * bucket["errors"] / bucket["attempts"], 6) == group["unexpectedErrorRatePct"]
independent["crossCheck"] = {
    "verifiedRounds": len(observed),
    "initialSnapshotIdenticalForAllRounds": True,
    "bookingRequestIdsUniqueAcrossBatch": len(all_ids),
    "wholeRunBookingOrders": sum(g["allPhaseOrders"] for g in counts.values()),
    "hostCpuPeakPctAcrossRounds": max(x[0] for x in resources),
    "driverCpuPeakPctOfHostAcrossRounds": max(x[1] for x in resources),
    "hostMinAvailableBytesAcrossRounds": min(x[2] for x in resources),
    "jtlRawBytes": sum(x[0] for x in raw_sizes),
    "jtlCompressedBytes": sum(x[1] for x in raw_sizes),
}
print(json.dumps(independent, ensure_ascii=False, indent=2))
