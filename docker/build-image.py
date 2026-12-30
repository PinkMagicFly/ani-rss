"""Verify a clean release build, then build one local linux/amd64 image."""
import hashlib
import io
import os
from pathlib import Path
import re
import subprocess
import xml.etree.ElementTree as ET
from zipfile import ZipFile


def check(condition, message):
    if not condition:
        raise SystemExit(message)


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def verify_jar(path, version, revision):
    with ZipFile(path) as jar:
        info = jar.read("BOOT-INF/classes/build_info").decode()
        match = re.fullmatch(r"version=(v1\.\d+)\nrevision=([0-9a-f]{40})\ncreated=(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ)\n", info)
        check(match and match.group(1, 2) == (version, revision), "build_info mismatch")
        manifest = jar.read("META-INF/MANIFEST.MF").decode().splitlines()
        check("Implementation-Version: " + version in manifest, "manifest mismatch")
        props = jar.read("META-INF/maven/ani.rss/ani-rss-application/pom.properties")
        check(b"version=" + version.encode() in props.splitlines(), "application POM mismatch")
        libs = [name for name in jar.namelist() if name.startswith("BOOT-INF/lib/")]
        ui = f"BOOT-INF/lib/ani-rss-ui-{version}.jar"
        check([name for name in libs if "ani-rss-ui-" in name] == [ui], "UI version mismatch")
        check(any("sqlite-jdbc-" in name for name in libs), "missing SQLite driver")
        check(not any(name.endswith(".exe") or "angus-mail" in name or "/v18/" in name
                      for name in jar.namelist()), "unexpected resource")
        with ZipFile(io.BytesIO(jar.read(ui))) as assets:
            index = assets.read("META-INF/dist/index.html").decode()
            scripts = re.findall(r'src="\./(assets/[^"]+\.js)"', index)
            check(scripts and all(assets.read("META-INF/dist/" + s) for s in scripts), "missing UI assets")
        print(info, len(libs), "libraries", scripts)
        return match[3]


def main():
    os.chdir(Path(__file__).resolve().parents[1])
    check(not git("status", "--porcelain"), "dirty checkout")
    revision = git("rev-parse", "HEAD")
    version = ET.parse("pom.xml").findtext("{*}version")
    for module in ("ani-rss-ui", "ani-rss-application"):
        check(ET.parse(module + "/pom.xml").findtext("{*}parent/{*}version") == version, "POM mismatch")
    path = Path("ani-rss-application/target/ani-rss.jar")
    created = verify_jar(path, version, revision)
    sha = hashlib.sha256(path.read_bytes()).hexdigest()
    check(Path(str(path) + ".sha256").read_text().split() == [sha, path.name], "JAR checksum mismatch")
    tag = "ani-rss:" + version
    check(not subprocess.check_output(["docker", "image", "ls", "-q", tag]), "local tag already exists")
    subprocess.run(["docker", "build", "--platform=linux/amd64", "--network=none", "--pull=false",
                    "-f", "docker/Dockerfile", "-t", tag, "--build-arg", "VERSION=" + version,
                    "--build-arg", "REVISION=" + revision, "--build-arg", "CREATED=" + created,
                    "--build-arg", "JAR_SHA256=" + sha, "."], check=True)
    subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}} {{.Os}}/{{.Architecture}}", tag], check=True)


if __name__ == "__main__":
    main()
