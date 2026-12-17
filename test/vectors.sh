#!/bin/sh
# Combine strict verdicts with their corresponding golden and lenient inputs.
set -eu
cd "${1:-../greenpack-rs/test_vectors/greenpack}"
for prefix in '' rust_ js_; do
    cat "${prefix}golden.txt" "${prefix}lenient.txt" | paste -d '|' - "${prefix}strict.txt"
done
