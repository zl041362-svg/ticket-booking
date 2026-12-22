"""Recompute every round from archived compressed samples, independently of run.py."""
import argparse
from collections import Counter
import csv
import gzip
import hashlib
import json
import math
from pathlib import Path
import statistics


def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def rows(path, delimiter=','):
    with gzip.open(path, 'rt', encoding='utf-8-sig', newline='') as stream:
        return list(csv.DictReader(stream, delimiter=delimiter))


def verify_round(directory, protocol, scenario, threads, repeat, mode, candidate, jar_hash, fixture):
    cfg = read(directory / 'params.json')
    actual = read(directory / 'result.json')
    initial = read(directory / 'initial.json')
    after = read(directory / 'after.json')
    assert cfg['candidate'] == candidate and cfg['jarSha256'] == jar_hash
    assert (cfg['jmeter']['scenario'], cfg['jmeter']['threads'], cfg['repeat'], cfg['mode']) == (scenario, threads, repeat, mode)
    assert initial == fixture[cfg['seed']]
    assert not actual['issues']
    assert cfg['jmeter']['thinkTimeMillis'] >= 5
    assert cfg.get('renewedSyntheticSessions',0) in (0,12)
    assert cfg['warmupSeconds'] == protocol[mode]['warmupSeconds']
    assert cfg['sampleSeconds'] == protocol[mode]['sampleSeconds']
    assert cfg['tailSeconds'] == protocol['tailSeconds']
    archive = directory / 'samples.jtl.gz'
    assert hashlib.sha256(gzip.decompress(archive.read_bytes())).hexdigest() == actual['jtlSha256']
    samples = rows(archive)
    anchors = {int(sample['anchorMs']) for sample in samples}
    assert len(anchors) == 1
    anchor = anchors.pop()
    start = anchor + cfg['warmupSeconds'] * 1000
    end = start + cfg['sampleSeconds'] * 1000
    early = [s for s in samples if anchor <= int(s['timeStamp']) < start]
    formal = [s for s in samples if start <= int(s['timeStamp']) < end]
    late = [s for s in samples if int(s['timeStamp']) >= end]
    assert early and late and len(early) + len(formal) + len(late) == len(samples)
    assert all(s['success'] == 'true' and s['businessOutcome'] == 'SUCCESS' and s['responseCode'] in ('200', '201') for s in samples)
    thread_counts = Counter(s['threadName'] for s in formal)
    assert len(thread_counts) == threads
    assert set(thread_counts) == {s['threadName'] for s in late}
    assert dict(thread_counts) == actual['formalThreads']
    durations = sorted(int(s['elapsed']) for s in formal)
    p95 = durations[math.ceil(.95 * len(durations)) - 1]
    assert [start, end] == actual['window']
    assert (len(formal), p95) == (actual['formal']['attempts'], actual['formal']['p95Millis'])
    assert len(formal) == actual['formal']['successes']
    assert not actual['formal']['unexpectedErrors'] and not actual['formal']['businessRejections']
    assert (len(samples), len(early), len(late)) == (actual['allRequests'], actual['warmupRequests'], actual['tailRequests'])
    if scenario == 'home':
        assert len({s['targetSession'] for s in formal}) == protocol['catalogDays']
    elif scenario == 'calendar':
        assert len({s['targetSession'].split('/')[1] for s in formal}) >= 2
    elif scenario == 'orders':
        for thread in thread_counts:
            assert {s['targetSession'] for s in formal if s['threadName'] == thread} == {'P1','P2','P3','P4','P5'}
    elif scenario == 'query':
        assert {s['targetSession'] for s in formal} == set(protocol['querySessions'])
    if scenario == 'booking':
        ledger = rows(directory / 'booking-ledger.tsv.gz', '\t')
        receipts = {s['requestId']: s['orderNo'] for s in samples}
        assert len(receipts) == len(samples) == len(ledger)
        assert len(set(receipts.values())) == len(receipts)
        assert receipts == {r['requestId']: r['orderNo'] for r in ledger}
        assert all(r['status'] == 'PENDING_PAYMENT' and int(r['quantity']) == int(r['reservationEvents']) == 1 for r in ledger)
        assert after['orders'] - initial['orders'] == after['reserved'] - initial['reserved'] == after['reservationEvents'] - initial['reservationEvents'] == initial['available'] - after['available'] == len(ledger)
        assert after['sold'] == initial['sold'] == 0 and after['tickets'] == initial['tickets'] and after['payments'] == initial['payments']
    else:
        assert initial == after
    assert after['capacity'] == after['available'] + after['reserved'] + after['sold']
    resources = [r for r in read(directory / 'resources.json') if start <= r['epochMs'] < end]
    assert len(resources) >= cfg['sampleSeconds'] // 2
    assert max(r['driverCpuPctOfHost'] for r in resources) < 85
    assert min(r['hostAvailableBytes'] for r in resources) >= 1024**3
    return {'directory':directory.name, 'scenario':scenario, 'threads':threads, 'repeat':repeat,
            'p95Millis':p95, 'formalSamples':len(formal), 'allSamples':len(samples),
            'schema':cfg['schema'], 'serverPid':cfg['serverPid'], 'renewedSyntheticSessions':cfg.get('renewedSyntheticSessions',0)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('root', type=Path)
    parser.add_argument('--mode', choices=['trial','formal'], default='formal')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    protocol = read(args.root / 'protocol.json')
    env = read(args.root / 'environment.json')
    fixture = read(args.root / 'fixture-state.json')
    mode_dir = args.root / args.mode
    declared = read(mode_dir / 'summary.json')
    selected = []
    for scenario in protocol['scenarios']:
        for threads in protocol[args.mode]['threads']:
            for repeat in range(1, protocol[args.mode]['repeats'] + 1):
                stem = f'{scenario}-t{threads}-r{repeat}'
                choices = [p for p in mode_dir.glob(stem+'*') if (p/'result.json').exists() and not read(p/'result.json')['issues']]
                assert len(choices) == 1, f'{stem}: {choices}'
                selected.append(verify_round(choices[0], protocol, scenario, threads, repeat, args.mode, env['candidate'], env['jarSha256'], fixture))
    assert len({r['schema'] for r in selected}) == len(selected)
    assert declared['roundCount'] == len(selected)
    groups = []
    for group in declared['groups']:
        subset = [r for r in selected if (r['scenario'],r['threads']) == (group['scenario'],group['threads'])]
        values = [r['p95Millis'] for r in subset]
        assert statistics.median(values) == group['p95MedianMillis']
        assert [min(values), max(values)] == group['p95RangeMillis']
        assert sum(r['formalSamples'] for r in subset) == group['attempts'] == group['successes']
        assert not group['unexpectedErrors'] and not group['businessRejections']
        assert group['targetMet'] == (statistics.median(values) <= protocol['targetsMillis'][group['scenario']])
        assert math.isclose(group['successThroughput'], group['successes'] / (len(subset) * protocol[args.mode]['sampleSeconds']))
        groups.append(group)
    result = {'mode':args.mode,'candidate':env['candidate'],'roundCount':len(selected),
              'allTargetsMet':all(g['targetMet'] for g in groups),'groups':groups,'rounds':selected}
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n',encoding='utf-8')
    print(f'AUDIT {len(selected)} rounds, {sum(r["formalSamples"] for r in selected)} formal samples, targets={result["allTargetsMet"]}')
    if not result['allTargetsMet']:raise SystemExit(1)


if __name__ == '__main__':
    main()
