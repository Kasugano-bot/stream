"""Run each UI sample in a fresh, identical process. No Internet or playback."""
import json
import statistics
import subprocess
import sys

samples = {}
for order in (("appkit", "swiftui"), ("swiftui", "appkit"), ("appkit", "swiftui")):
    for backend in order:
        result = subprocess.run([sys.argv[1], "benchmark", backend, *sys.argv[2:]],
                                check=True, capture_output=True, text=True)
        report = json.loads(result.stdout.splitlines()[-1])
        samples.setdefault(report["backend"], []).append(report)
metrics = ["cpu_ms", "cpu_one_core_percent", "p95_cpu_ms", "maximum_rss_bytes"]
print(json.dumps({"trials": samples, "medians": {
    name: {metric: round(statistics.median(run[metric] for run in runs), 3) for metric in metrics}
    for name, runs in samples.items()
}}, indent=2))
