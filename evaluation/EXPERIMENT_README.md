# DataPilot comparison harness

The experiment source, tests, prompts, synthetic fixture and offline tokenizer form a baseline for local verification. Historical trial records, ledger, credentials and raw database data are intentionally excluded. The real comparison also requires the separately protected historical ledger, snapshot key, read-only MySQL account and verified V2 Gold dataset; do not copy secrets into this repository.

Run the offline Maven tests with `mvn -o test`. `ComparisonMockCli` is synthetic only. The comparison preview is `ExperimentCli --mode=real --comparison=true --dry-run=true --run-id=comparison-20261203 --seed=42`; it checks the original manifest and ledger checksums and does not read credentials or call a model. Real execution requires explicit authorization and omits `--dry-run=true`; it stops when cumulative limits are reached or any request is unresolved. A preview does not prove the full real transport or recovery path.

The fixed plan is two paired blocks per repeat: phase 1 varies tool protocol for shop and order cases; phase 2 varies order evidence prompt with the improved protocol. The original JDBC configuration is held constant. All uncertain semantic claims require manual review; successful SQL is not proof of a correct answer. Neither synthetic usage nor peak-price estimates are actual provider billing.
