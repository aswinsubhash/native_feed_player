# Device Matrix Report Template

> Copy this file to `doc/device-matrix/<release-tag>.md` and fill each row.

## Build Metadata

- Release tag:
- Commit:
- Package version:
- Build date (UTC):

## Device Matrix

| Platform | Device | OS | Network | Build Variant | Result |
| --- | --- | --- | --- | --- | --- |
| Android |  |  | Wi-Fi / LTE | debug / release | pass / fail |
| iOS |  |  | Wi-Fi / LTE | debug / release | pass / fail |

## Scenario Results

| Scenario | Pass/Fail | Notes |
| --- | --- | --- |
| fast fling churn |  |  |
| playback pause/resume |  |  |
| loop stability |  |  |
| pause/resume app |  |  |
| network loss/recovery |  |  |

## Metrics Summary (from `tool/benchmark_report.dart`)

| Device | Scenario | Duration (s) | Metric Samples | First Frame P50 (ms) | First Frame P95 (ms) | Max Rebuffer | Max Dropped Frames |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
|  |  |  |  |  |  |  |  |

## Observations

-

## Release Decision

- Ship / Hold:
- Reason:
