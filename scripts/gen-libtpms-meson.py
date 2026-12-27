#!/usr/bin/env python3
"""Generate a meson.build for libtpms (TPM 2.0 + OpenSSL backend) from src/Makefile.am,
so it builds without autotools. Usage: gen-libtpms-meson.py <libtpms-src-dir>"""
import os
import re
import sys

root = sys.argv[1]
am = open(os.path.join(root, "src/Makefile.am")).read()

# Collect every "<var> = / += \ ... " assignment body.
def sources(var):
    out = []
    for m in re.finditer(rf"^{var}\s*\+?=\s*((?:.*\\\n)*.*)$", am, re.M):
        body = m.group(1).replace("\\\n", " ")
        out += [w for w in body.split() if w.endswith(".c")]
    return out

tpm2 = sources("libtpms_tpm2_la_SOURCES")
lib = sources("libtpms_la_SOURCES")
# keep the OpenSSL backend only (skip freebl, TPM1.2)
tpm2 = [s for s in tpm2 if "freebl" not in s]
srcs = sorted(set(lib + tpm2 + ["tpm_tpm2_interface.c", "tpm_tpm2_tis.c"]))
missing = [s for s in srcs if not os.path.exists(os.path.join(root, "src", s))]
if missing:
    sys.exit(f"missing sources: {missing}")

# bionic has no BSD index(); it is strchr()
rp = os.path.join(root, "src/tpm2/RuntimeProfile.c")
text = open(rp).read()
open(rp, "w").write(re.sub(r"\bindex\(", "strchr(", text))

open(os.path.join(root, "config.h"), "w").write(
    "#define WITH_TPM2 1\n#define USE_OPENSSL_CRYPTO_LIBRARY 1\n")

defs = [
    "-include", "strings.h", "-include", "tpm_library_conf.h", "-DTPM_LIBTPMS_CALLBACKS", "-DTPM_NV_DISK",
    "-D_POSIX_", "-DTPM_POSIX", "-DOPENSSL_SUPPRESS_DEPRECATED",
    "-DUSE_OPENSSL_FUNCTIONS_SYMMETRIC=1", "-DUSE_OPENSSL_FUNCTIONS_EC=1",
    "-DUSE_OPENSSL_FUNCTIONS_ECDSA=1", "-DUSE_OPENSSL_FUNCTIONS_RSA=1",
    "-DUSE_OPENSSL_FUNCTIONS_SSKDF=1", "-DUSE_EC_POINT_GET_AFFINE_COORDINATES_API=1",
    "-Wno-unused-parameter", "-Wno-sign-compare", "-fPIC",
]
meson = f"""project('libtpms', 'c', version: '0.10.1', default_options: ['c_std=gnu11', 'warning_level=0'])
crypto = dependency('libcrypto', static: true)
inc = include_directories('.', 'include/libtpms', 'src', 'src/tpm2', 'src/tpm2/crypto', 'src/tpm2/crypto/openssl')
lib = static_library('tpms', {[os.path.join('src', s) for s in srcs]},
  include_directories: inc, c_args: {defs}, dependencies: crypto, install: true)
install_headers('include/libtpms/tpm_library.h', 'include/libtpms/tpm_error.h', 'include/libtpms/tpm_types.h',
  'include/libtpms/tpm_memory.h', 'include/libtpms/tpm_nvfilename.h', 'include/libtpms/tpm_tis.h', subdir: 'libtpms')
import('pkgconfig').generate(lib, name: 'libtpms', description: 'TPM 2.0 emulation', requires: 'libcrypto')
"""
open(os.path.join(root, "meson.build"), "w").write(meson)
print(f"libtpms: {len(srcs)} sources")
