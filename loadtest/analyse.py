"""
Reads a JMeter .jtl and reports the numbers the throughput target asks for.

Deliberately independent of JMeter's own HTML report: a second reading of the
raw samples is a check on the first, and the raw file is what an examiner can
be handed to verify the claim themselves.
"""
import csv, io, sys, collections

path = sys.argv[1] if len(sys.argv) > 1 else 'loadtest/results.jtl'

codes = collections.Counter()
lat, ts = [], []
with io.open(path, encoding='utf-8', errors='replace') as f:
    for row in csv.DictReader(f):
        codes[row.get('responseCode', '?')] += 1
        try:
            ts.append(int(row['timeStamp']))
            if row.get('success') == 'true':
                lat.append(int(row['elapsed']))
        except (KeyError, ValueError):
            pass

total = sum(codes.values())
if total == 0:
    print('no samples in ' + path)
    raise SystemExit(1)

print('=== response codes (%d samples) ===' % total)
for code, n in codes.most_common(6):
    print('  %-44s %7d  %5.1f%%' % (code[:44], n, n * 100.0 / total))

span = (max(ts) - min(ts)) / 1000.0 if ts else 0
achieved = total / span if span else 0

lat.sort()
def pct(q):
    return lat[min(len(lat) - 1, int(len(lat) * q))] if lat else 0

errors = 100.0 * (total - len(lat)) / total

print()
print('=== TC06 against the target ===')
print('  %-22s %-14s %-14s %s' % ('metric', 'target', 'measured', 'verdict'))
print('  %-22s %-14s %-14s %s' % ('-' * 22, '-' * 14, '-' * 14, '-------'))
print('  %-22s %-14s %-14s %s' % (
    'throughput', '>= 1500/sec', '%.0f/sec' % achieved,
    'PASS' if achieved >= 1500 else 'BELOW'))
print('  %-22s %-14s %-14s %s' % (
    'p95 latency', '< 250 ms', '%d ms' % pct(.95),
    'PASS' if pct(.95) < 250 else 'FAIL'))
print('  %-22s %-14s %-14s %s' % (
    'error rate', '~ 0%', '%.2f%%' % errors,
    'PASS' if errors < 1 else 'FAIL'))
print()
print('  window   %.1f s' % span)
print('  latency  p50 %d | p90 %d | p95 %d | p99 %d | max %d  (ms)'
      % (pct(.50), pct(.90), pct(.95), pct(.99), lat[-1] if lat else 0))
