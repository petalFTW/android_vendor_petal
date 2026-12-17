#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for source in tests/*.cpp; do
    "${CXX:-g++}" -std=c++17 -O2 -pthread -Ijni "$source" -o "$tmp/check"
    "$tmp/check"
done
