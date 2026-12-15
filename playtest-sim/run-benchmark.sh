#!/usr/bin/env bash
# 生成一份较大对局并测量权威检查点解析、隔离执行与发布序列化耗时。
# 产物：${PLAYTEST_OUTPUT_ROOT:-.local}/benchmark-*/performance-report.md
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUTPUT_ROOT="${PLAYTEST_OUTPUT_ROOT:-$ROOT/.local}"
mkdir -p "$OUTPUT_ROOT"
RUN_DIR="$(mktemp -d "$OUTPUT_ROOT/benchmark.XXXXXX")"
REPORT="$RUN_DIR/performance-report.md"
ARGS="${1:---players 8 --size large --turns 5 --runs 5}"
cd "$ROOT"
./gradlew :tests:authorityBenchmark -Pbenchmark.args="$ARGS" "-Dunciv.benchmark.output=$REPORT"
echo "[benchmark] report: $REPORT"
