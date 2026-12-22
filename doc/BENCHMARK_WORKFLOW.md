# Benchmark Workflow

This workflow produces reproducible scenario metrics for the release device matrix.

## 1. Run integration benchmark on a physical device

From the `example/` directory of this repository:

```bash
flutter test integration_test/plugin_integration_test.dart -d <device-id> | tee benchmark_<device-id>.log
```

One full run emits four scenarios for each render mode. Keep all eight
summaries in the same log. The integration tests emit structured lines like:

`NFP_BENCHMARK_SUMMARY {"scenario":"fast_fling", ...}`

## 2. Convert log to markdown summary

From the repository root:

```bash
dart run tool/benchmark_report.dart \
  --log example/benchmark_<device-id>.log \
  --device "<device name>" \
  --os "<os version>" \
  --variant "debug" \
  --out doc/device-matrix/<device-id>.md
```

Use `--append` if you want to keep adding runs to the same report file.

## 3. Fill release template

Start from:

- `doc/DEVICE_MATRIX_REPORT_TEMPLATE.md`

Then paste each per-device summary table and mark pass/fail for:

- fast fling churn
- playback pause/resume
- loop stability
- network loss/recovery
