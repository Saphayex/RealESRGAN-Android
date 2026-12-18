#!/usr/bin/env bash
set -euo pipefail
if [ "$#" -ne 2 ]; then
    echo "usage: bash $0 /path/to/ncnn-20250503-ubuntu-2204 /path/to/output-binary" >&2
    exit 2
fi
src="$(cd "$(dirname "$0")" && pwd)"
ncnn="$1"
"${CXX:-g++}" -std=c++17 -O2 -fopenmp -pthread -I"$ncnn/include/ncnn" \
    "$src/reference.cc" -L"$ncnn/lib" -Wl,--start-group -lncnn -lglslang -lSPIRV \
    -lMachineIndependent -lGenericCodeGen -lOSDependent -Wl,--end-group -ldl -o "$2"
