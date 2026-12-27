#!/usr/bin/env python3
"""Rebuild and install ALogin's local patch of smart-http-common (R-07 / B1-1).

The patched artifact keeps upstream coordinates org.noear:smart-http-common but uses a
custom version (2.5.22-alogin.1) so the Maven build can pin it without silently falling
back to the unpatched 2.5.22 from the local cache. Only one class is replaced:
org/smartboot/http/common/io/PostInputStream*.class.

Usage (from the repo root):
    py libs/smart-http-common-patch/build.py             # rebuild + verify + install into .mvnrepo
    py libs/smart-http-common-patch/build.py --verify    # rebuild, compare with committed prebuilt, check install
    py libs/smart-http-common-patch/build.py --no-install

Outputs:
    libs/smart-http-common-patch/prebuilt/smart-http-common-2.5.22-alogin.1.jar
    libs/smart-http-common-patch/prebuilt/smart-http-common-2.5.22-alogin.1.pom
    libs/smart-http-common-patch/prebuilt/SHA256SUMS
    .mvnrepo/org/noear/smart-http-common/2.5.22-alogin.1/{jar,pom}

Requires: JDK 25 javac (or JAVA_HOME) and Python 3. Only stdlib.
"""
import argparse
import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

VERSION = "2.5.22-alogin.1"
UPSTREAM_VERSION = "2.5.22"
GROUP_PATH = "org/noear/smart-http-common"
UPSTREAM_JAR_SHA256 = "A6DED946EF02C2EE99C155DD7FA80252490717CA6DFDE99AA9BB5D510A2DEFF1"
# Entries replaced by the compiled source (inner/anonymous/synthetic classes included).
REPLACED_PREFIX = "org/smartboot/http/common/io/PostInputStream"
FIXED_ZIP_TIME = (2026, 12, 15, 0, 0, 0)
FIXED_ZIP_MODE = 0o100644

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
SRC = os.path.join(HERE, "src", "org", "smartboot", "http", "common", "io", "PostInputStream.java")
POM_TEMPLATE = os.path.join(HERE, "pom", "smart-http-common-2.5.22-alogin.1.pom")
DIST = os.path.join(HERE, "prebuilt")
DIST_JAR = os.path.join(DIST, "smart-http-common-%s.jar" % VERSION)
DIST_POM = os.path.join(DIST, "smart-http-common-%s.pom" % VERSION)
DIST_SUMS = os.path.join(DIST, "SHA256SUMS")
M2 = os.path.join(REPO, ".mvnrepo", *GROUP_PATH.split("/"), VERSION)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def find_javac() -> str:
    candidates = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(os.path.join(java_home, "bin", "javac.exe" if os.name == "nt" else "javac"))
    candidates.append(r"C:\Program Files\Zulu\zulu-25\bin\javac.exe")
    for c in candidates:
        if c and os.path.isfile(c):
            return c
    found = shutil.which("javac")
    if found:
        return found
    raise SystemExit("javac not found (set JAVA_HOME or install JDK 25)")


def find_upstream_jar(explicit=None):
    cands = []
    if explicit:
        cands.append(explicit)
    cands += [
        os.path.join(REPO, ".mvnrepo", *GROUP_PATH.split("/"), UPSTREAM_VERSION,
                     "smart-http-common-%s.jar" % UPSTREAM_VERSION),
        r"D:\C\Apleax\org\noear\smart-http-common\%s\smart-http-common-%s.jar" % (UPSTREAM_VERSION, UPSTREAM_VERSION),
    ]
    for c in cands:
        if c and os.path.isfile(c):
            if sha256_file(c).upper() != UPSTREAM_JAR_SHA256:
                raise SystemExit("upstream jar sha256 mismatch: %s (expected %s)" % (c, UPSTREAM_JAR_SHA256))
            return c
    raise SystemExit("upstream smart-http-common-%s.jar not found; tried: %s" % (UPSTREAM_VERSION, cands))


def find_compile_cp(upstream_jar: str):
    cp = [upstream_jar]
    probes = [
        os.path.join(REPO, ".mvnrepo", "io", "github", "smartboot", "socket", "aio-core", "2.0.0", "aio-core-2.0.0.jar"),
        os.path.join(REPO, ".mvnrepo", "io", "github", "smartboot", "socket", "aio-pro", "2.0.0", "aio-pro-2.0.0.jar"),
        r"D:\C\Apleax\io\github\smartboot\socket\aio-core\2.0.0\aio-core-2.0.0.jar",
        r"D:\C\Apleax\io\github\smartboot\socket\aio-pro\2.0.0\aio-pro-2.0.0.jar",
    ]
    for p in probes:
        if os.path.isfile(p):
            cp.append(p)
    return cp


def compile_patch(javac: str, upstream_jar: str, out_dir: str):
    cp = os.pathsep.join(find_compile_cp(upstream_jar))
    cmd = [javac, "--release", "8", "-encoding", "UTF-8", "-cp", cp, "-d", out_dir, SRC]
    print("+ " + " ".join(cmd))
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.stdout:
        print(proc.stdout, end="")
    if proc.stderr:
        print(proc.stderr, end="", file=sys.stderr)
    if proc.returncode != 0:
        raise SystemExit("javac failed rc=%d" % proc.returncode)
    classes = []
    base = os.path.join(out_dir, *REPLACED_PREFIX.split("/")[:-1])  # org/smartboot/http/common/io
    for name in sorted(os.listdir(base)):
        if name.startswith("PostInputStream") and name.endswith(".class"):
            rel = os.path.relpath(os.path.join(base, name), out_dir).replace(os.sep, "/")
            classes.append(rel)
    if "org/smartboot/http/common/io/PostInputStream.class" not in classes:
        raise SystemExit("compiled PostInputStream.class not found in %s" % base)
    return classes


def build_jar(upstream_jar: str, classes_dir: str, out_jar: str):
    """Copy upstream jar, replacing only PostInputStream*.class; deterministic metadata."""
    with zipfile.ZipFile(upstream_jar, "r") as zin:
        names = zin.namelist()
        replaced = set()
        compiled = sorted(
            os.path.relpath(os.path.join(root, f), classes_dir).replace(os.sep, "/")
            for root, _dirs, files in os.walk(classes_dir) for f in files if f.endswith(".class")
        )
        for c in compiled:
            if not c.startswith(REPLACED_PREFIX):
                raise SystemExit("unexpected compiled class outside patch scope: " + c)
        with zipfile.ZipFile(out_jar, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as zout:
            for info in zin.infolist():
                name = info.filename
                if name.startswith(REPLACED_PREFIX) and name.endswith(".class"):
                    replaced.add(name)
                    continue
                zi = zipfile.ZipInfo(name, FIXED_ZIP_TIME)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.external_attr = FIXED_ZIP_MODE << 16
                zi.create_system = 3
                zout.writestr(zi, zin.read(name))
            for rel in compiled:
                with open(os.path.join(classes_dir, *rel.split("/")), "rb") as fh:
                    data = fh.read()
                zi = zipfile.ZipInfo(rel, FIXED_ZIP_TIME)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.external_attr = FIXED_ZIP_MODE << 16
                zi.create_system = 3
                zout.writestr(zi, data)
    # audit: list replaced/added/removed entries vs upstream
    with zipfile.ZipFile(upstream_jar, "r") as zin, zipfile.ZipFile(out_jar, "r") as zout:
        up = {i.filename: sha256_bytes(zin.read(i.filename)) for i in zin.infolist()}
        new = {i.filename: sha256_bytes(zout.read(i.filename)) for i in zout.infolist()}
    changed = sorted(n for n in set(up) | set(new) if up.get(n) != new.get(n))
    print("jar entries: upstream=%d patched=%d" % (len(up), len(new)))
    print("changed entries (%d):" % len(changed))
    for n in changed:
        print("  %s  upstream=%s patched=%s" % (n, (up.get(n) or "-")[:12], (new.get(n) or "-")[:12]))
    allowed = {n for n in changed if n.startswith(REPLACED_PREFIX)}
    unexpected = sorted(set(changed) - allowed)
    if unexpected:
        raise SystemExit("unexpected jar entry changes: %s" % unexpected)
    return changed


def render_pom(out_pom: str):
    with open(POM_TEMPLATE, "r", encoding="utf-8") as fh:
        text = fh.read()
    if "@VERSION@" not in text:
        raise SystemExit("POM template missing @VERSION@")
    with open(out_pom, "w", encoding="utf-8", newline="\n") as fh:
        fh.write(text.replace("@VERSION@", VERSION))


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--upstream-jar", default=None)
    ap.add_argument("--verify", action="store_true", help="do not overwrite prebuilt; compare rebuild hash with committed prebuilt")
    ap.add_argument("--no-install", action="store_true")
    ns = ap.parse_args()

    upstream = find_upstream_jar(ns.upstream_jar)
    print("upstream jar: %s" % upstream)
    print("upstream sha256: %s" % sha256_file(upstream).upper())
    javac = find_javac()
    # Sandbox note: the OS temp dir and Python 3.15 TemporaryDirectory (0700 ACL) can be
    # read-only/unwritable here; use a plain dir under <repo>/.tmp (gitignored) instead.
    tmp = os.path.join(REPO, ".tmp", "shc-patch-%d" % os.getpid())
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(os.path.join(tmp, "classes"), exist_ok=True)
    try:
        return _main_with_tmp(ns, upstream, javac, tmp)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def _main_with_tmp(ns, upstream, javac, tmp) -> int:
    classes_dir = os.path.join(tmp, "classes")
    if True:
        compile_patch(javac, upstream, classes_dir)
        tmp_jar = os.path.join(tmp, "patched.jar")
        tmp_pom = os.path.join(tmp, "patched.pom")
        build_jar(upstream, classes_dir, tmp_jar)
        render_pom(tmp_pom)
        jar_hash = sha256_file(tmp_jar).upper()
        pom_hash = sha256_file(tmp_pom).upper()
        print("rebuilt jar sha256: %s" % jar_hash)
        print("rebuilt pom sha256: %s" % pom_hash)

        if ns.verify:
            if not os.path.isfile(DIST_JAR):
                raise SystemExit("prebuilt jar missing: " + DIST_JAR)
            committed = sha256_file(DIST_JAR).upper()
            print("committed prebuilt jar sha256: %s" % committed)
            if committed != jar_hash:
                raise SystemExit("REBUILD MISMATCH: prebuilt jar differs from rebuilt jar")
            if os.path.isfile(DIST_POM):
                cpom = sha256_file(DIST_POM).upper()
                if cpom != pom_hash:
                    raise SystemExit("dist pom differs from template render")
            print("VERIFY OK: rebuild matches committed prebuilt jar")
        else:
            os.makedirs(DIST, exist_ok=True)
            shutil.copyfile(tmp_jar, DIST_JAR)
            shutil.copyfile(tmp_pom, DIST_POM)
            with open(DIST_SUMS, "w", encoding="ascii", newline="\n") as fh:
                fh.write("%s  %s\n" % (jar_hash.lower(), os.path.basename(DIST_JAR)))
                fh.write("%s  %s\n" % (pom_hash.lower(), os.path.basename(DIST_POM)))
                fh.write("%s  upstream-smart-http-common-%s.jar\n" % (UPSTREAM_JAR_SHA256.lower(), UPSTREAM_VERSION))
            print("prebuilt -> %s" % DIST_JAR)
            print("prebuilt -> %s" % DIST_POM)
            print("sums -> %s" % DIST_SUMS)

        if ns.no_install:
            return 0
        os.makedirs(M2, exist_ok=True)
        dst_jar = os.path.join(M2, "smart-http-common-%s.jar" % VERSION)
        dst_pom = os.path.join(M2, "smart-http-common-%s.pom" % VERSION)
        shutil.copyfile(os.path.join(tmp, "patched.jar"), dst_jar)
        shutil.copyfile(os.path.join(tmp, "patched.pom"), dst_pom)
        print("installed -> %s" % dst_jar)
        print("installed -> %s" % dst_pom)
        if sha256_file(dst_jar).upper() != jar_hash:
            raise SystemExit("install verification failed")
        print("INSTALL OK: local repo now has %s:%s:%s" % ("org.noear", "smart-http-common", VERSION))
    return 0


if __name__ == "__main__":
    sys.exit(main())
