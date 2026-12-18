# Catalog 0.22.0 lightweight adoption — 2026-12-18

Updated the shared catalog/fixtures/replay/transitive-SLT pin from **0.20.0**
to final **0.22.0 from Maven Central**, release tag `v0.22.0`, source commit
`1de615b0e712a377f70266fb9c424319370272eb`. README and default bundle guards
now select the same version. No snapshot or sibling-built JAR was used.

## Compatibility and scope

- Reviewed the producer's 0.21 and 0.22 consumer/release notes. Compiled the main
  and test source sets against 0.22.0: 0.21 changed Kotlin-generated
  `DucklakeColumn` constructor/copy signatures, so this is not a JAR-only swap.
- No production-source adaptation was needed. Current INSERT-default APIs are
  not enabled; historical backfill still reads `initialDefault`. The existing
  scalar-only development inline writer is not broadened to nested maps.
- Library decoding fixes are consumed without copying their implementation or
  repeating catalog-library verification. Their broader native/map/timestamp
  qualification remains with the producer's release evidence.
- Doris API30 SDK/FE/BE, DuckDB JDBC **2.0.1.0**, brikk-sql **0.18.1**, format
  **1.0** admission, bounded planning/cleanup settings, feature flags, goldens,
  skip lists and mirror minimums remain unchanged. No DuckLake 1.1 enablement.
- The old normal ZIP still contained catalog 0.18.0 despite the 0.20.0 source
  pin. It and its receipt are preserved under the evidence root's
  `previous-default/`; the normal ZIP now contains exactly the 0.22.0 catalog.

## Lightweight verification: PASS

One Gradle invocation, **53 seconds**, one worker, two-CPU quota, 4 GiB hard
memory cap and no swap:

- Main/test compilation, Detekt, assembly, package identity and exact dependency
  recording pass. Java17 runtime floor: **25,003 classes**, all supported.
- **19/19 filtered Java25 and 19/19 filtered Java17 tests pass**, zero
  failures/errors/skips. Only `DuckLakeBackfillDefaultTest`,
  `DuckLakeReplayConformanceTest`, `DorisBaselineContractTest` and
  `DuckLakeConnectorCapabilitiesTest` were selected.
- **3/3** release-bundle Python guards pass; old/mixed/snapshot/duplicate
  catalog bundles still refuse before infrastructure work.
- All four resolved final JARs match the producer's published SHA-256 receipt,
  preserved in [`catalog-0.22.0-SHA256SUMS`](catalog-0.22.0-SHA256SUMS).
  Runtime/test-runtime resolution contains no older catalog-family versions.
- Independent `plugin_preflight.verify_bundle` validation passes. The catalog
  inside the ZIP has the expected hash. Test fixtures, replay, SLT and brikk-sql
  are not bundled. Compile SDK hashes and all unrelated runtime dependency
  bytes match the previous normal bundle.
- Tested tracked sources stayed unchanged during verification. Existing JUnit
  XML was preserved before the filtered checks.

No full suites, root `check`, full Python controller suite, corpus campaign,
catalog-library verification, Docker fixture, live FE/BE test or deployment
was run. No failures required retries. Documentation-only closeout reused results.
This is a dependency catch-up, not a connector release or broader qualification.

## Rebuilt local bundle

```text
build_id doris-ducklake-v1-bfb27295c47e1ad72d2bbb5e11b5a99b464178042904a5dc2bc99e4ad711bdcc
plugin_zip_sha256 4ff50b180f39b1cd81082d601a9a9791c70d1d0846597614ca0bc150b750c164
provider_jar_sha256 eb10fb830c85ed3feca06d857e211454c3e76aa5298fc8db3c025379bbb7fad3
compile_sdk_id 4a7cee96b2ec0f055f902112481571e409f728161e6eefdb2a451f30fa4ee2eb
```

ZIP and adjacent identity receipt remain in `build/distributions/`.
Evidence root: `build/validation/catalog-0.22.0-light/`, including
`summary.json`, `light-checks.log`, `bundle-guards.log`, per-JVM JUnit XML,
source hashes, exact dependency report and preserved prior outputs.

No push, release, tag, publication or deployment was performed.
