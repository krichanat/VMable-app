#!/usr/bin/env bash
set -e
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT/firmware/src/edk2"
export PYTHON_COMMAND=python3 WORKSPACE=$PWD
export CLANG_BIN=$("$ROOT/scripts/sdk")/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin/
export PATH=$CLANG_BIN:$PATH
set +u; source edksetup.sh BaseTools >/dev/null; set -u
build -a AARCH64 -t CLANGDWARF -b RELEASE -p ArmVirtPkg/ArmVirtQemu.dsc -n 12 \
  -D NETWORK_ENABLE=FALSE -D SECURE_BOOT_ENABLE=TRUE -D TPM2_ENABLE=TRUE -D TPM2_CONFIG_ENABLE=TRUE
