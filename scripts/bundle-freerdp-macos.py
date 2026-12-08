#!/usr/bin/env python3
"""Bundle the linked Mach-O dependency closure without retaining Homebrew paths."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


def run(*args):
    return subprocess.check_output([str(arg) for arg in args], text=True).strip()


def library_id(path):
    lines = run("otool", "-D", path).splitlines()
    return lines[1].strip() if len(lines) > 1 else None


def dependencies(path):
    own_id = library_id(path)
    result = []
    for line in run("otool", "-L", path).splitlines()[1:]:
        name = line.strip().split(" (compatibility version", 1)[0]
        if name != own_id:
            result.append(name)
    return result


def rpaths(path):
    return re.findall(r"cmd LC_RPATH\s+cmdsize \d+\s+path (.*?) \(offset", run("otool", "-l", path))


def is_system(name):
    return name.startswith(("/usr/lib/", "/System/Library/"))


def expand(name, loader, executable):
    return Path(name.replace("@loader_path", str(loader.parent)).replace("@executable_path", str(executable.parent)))


def resolve(name, loader, executable, search_paths):
    if name.startswith("@rpath/"):
        suffix = name[len("@rpath/"):]
        candidates = [expand(root, loader, executable) / suffix for root in rpaths(loader)]
        candidates += [root / suffix for root in search_paths]
    else:
        candidates = [expand(name, loader, executable)]
    for path in candidates:
        if path.is_file():
            return path.resolve()
    raise RuntimeError(f"Cannot resolve {name} loaded by {loader}")


def copy_licenses(source, destination):
    count = 0
    for path in sorted(source.rglob("*")):
        if not path.is_file():
            continue
        name = path.name.lower()
        license_name = re.match(r"^(licen[cs]e|copying|copyright|notice|ofl|ftl|a?gpl|lgpl)([._0-9-]|$)", name)
        license_directory = any(part.lower() in {"licenses", "licences"} for part in path.relative_to(source).parts[:-1])
        if license_name or license_directory:
            target = destination / path.relative_to(source)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
            count += 1
    if count == 0:
        raise RuntimeError(f"No license notices found in {source}; cannot distribute this dependency")


def supplement_freetype_license(keg, destination):
    supplements = Path(__file__).resolve().parent / "licenses/freetype"
    if not any(destination.rglob("FTL.TXT")):
        notice = keg / "LICENSE.TXT"
        if not notice.is_file() or "docs/FTL.TXT" not in notice.read_text():
            raise RuntimeError("Unrecognized FreeType license notice; review the current upstream terms")
        source = json.loads((supplements / "SOURCE.json").read_text())
        license_file = supplements / "FTL.TXT"
        if hashlib.sha256(license_file.read_bytes()).hexdigest() != source["sha256"]:
            raise RuntimeError("Vendored FreeType license checksum mismatch")
        target = destination / "docs/FTL.TXT"
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(license_file, target)
        shutil.copy2(supplements / "SOURCE.json", destination / "FTL-SOURCE.json")
    shutil.copy2(supplements / "NOTICE.txt", destination / "TERMORA-NOTICE.txt")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("prefix", "source", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    for name in ("arch", "version", "source-sha256"):
        parser.add_argument("--" + name, required=True)
    parser.add_argument("--patch", type=Path, action="append", default=[])
    args = parser.parse_args()
    prefix, source, output = (path.resolve() for path in (args.prefix, args.source, args.output))
    if output.exists():
        raise RuntimeError(f"Output already exists: {output}")
    executable = prefix / "bin/sdl-freerdp"
    if not executable.is_file():
        raise RuntimeError(f"SDL3 executable missing: {executable}")
    for name in ("bin", "lib", "licenses"):
        (output / name).mkdir(parents=True)

    executable = executable.resolve()
    copied = {executable: output / "bin/sdl-freerdp"}
    origins = {"sdl-freerdp": executable}
    edges = {}
    search_paths = [prefix / "lib"] + [expand(value, executable, executable) for value in rpaths(executable)]
    pending = [executable]
    while pending:
        original = pending.pop()
        target = copied[original]
        shutil.copy2(original, target)
        target.chmod(0o755)
        if args.arch not in run("lipo", "-archs", original).split():
            raise RuntimeError(f"Wrong architecture in {original}")
        edges[original] = []
        for dependency in dependencies(original):
            if is_system(dependency):
                continue
            resolved = resolve(dependency, original, executable, search_paths)
            if ".framework" in str(resolved):
                raise RuntimeError(f"Unexpected non-system framework; package it explicitly: {resolved}")
            if resolved not in copied:
                if resolved.name in origins and origins[resolved.name] != resolved:
                    raise RuntimeError(f"Conflicting library names: {resolved} and {origins[resolved.name]}")
                origins[resolved.name] = resolved
                copied[resolved] = output / "lib" / resolved.name
                pending.append(resolved)
            edges[original].append((dependency, copied[resolved]))

    for original, target in copied.items():
        # Existing bottle signatures become invalid when the load commands change.
        subprocess.run(["codesign", "--remove-signature", str(target)], capture_output=True, check=False)
        for old_name, library in edges[original]:
            relative = os.path.relpath(library, target.parent)
            run("install_name_tool", "-change", old_name, "@loader_path/" + relative, target)
        if original != executable:
            run("install_name_tool", "-id", "@rpath/" + target.name, target)
        for value in set(rpaths(target)):
            run("install_name_tool", "-delete_rpath", value, target)
        for dependency in dependencies(target):
            if not is_system(dependency):
                if not dependency.startswith("@loader_path/") or not expand(dependency, target, copied[executable]).is_file():
                    raise RuntimeError(f"Non-relocatable dependency: {target}: {dependency}")

    copy_licenses(source, output / "licenses/freerdp")
    for patch in args.patch:
        shutil.copy2(patch, output / "licenses/freerdp" / patch.name)
    (output / "licenses/freerdp/TERMORA-MODIFICATIONS.txt").write_text(
        "Termora modifies the SDL3 client's exit status handling and declares its direct "
        "SDL3_ttf dependency for separately installed headers and libraries. Event names introduced "
        "in SDL 3.6.0 are guarded by their actual version. Normal disconnect, logoff, "
        "user close and cancellation return zero; startup, protocol and event-loop errors "
        "retain their failure status. The accompanying patches contain the exact changes.\n"
    )
    cellar = Path(run("brew", "--cellar")).resolve()
    formulae = {}
    for original in copied:
        if original.is_relative_to(prefix):
            continue
        if not original.is_relative_to(cellar):
            raise RuntimeError(f"Dependency outside the build prefix/Homebrew Cellar: {original}")
        formula, version = original.relative_to(cellar).parts[:2]
        if formula not in formulae:
            keg = cellar / formula / version
            copy_licenses(keg, output / "licenses" / formula)
            if formula == "freetype":
                supplement_freetype_license(keg, output / "licenses" / formula)
            receipt = keg / "INSTALL_RECEIPT.json"
            if receipt.is_file():
                shutil.copy2(receipt, output / "licenses" / formula / receipt.name)
            formulae[formula] = version

    # Every patched arm64 Mach-O needs a valid signature even for local development.
    # The app packaging step replaces these ad-hoc signatures with the release identity.
    for target in sorted(copied.values(), key=lambda path: path == copied[executable]):
        run("codesign", "--force", "--sign", "-", target)
        run("codesign", "--verify", "--strict", target)

    manifest = {
        "freerdpVersion": args.version,
        "sourceUrl": f"https://pub.freerdp.com/releases/freerdp-{args.version}.tar.gz",
        "sourceSha256": args.source_sha256,
        "patches": {patch.name: hashlib.sha256(patch.read_bytes()).hexdigest() for patch in args.patch},
        "architecture": args.arch,
        "client": "bin/sdl-freerdp",
        "homebrewBuildDependencies": formulae,
        "files": {
            str(path.relative_to(output)): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in sorted(copied.values())
        },
    }
    (output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    # Relocation and a clean environment catch absolute build/Homebrew paths in dyld commands.
    with tempfile.TemporaryDirectory(prefix="termora-rdp-relocation-") as temporary:
        relocated = Path(temporary) / "FreeRDP runtime"
        shutil.copytree(output, relocated)
        result = subprocess.run(
            [str(relocated / "bin/sdl-freerdp"), "/version"],
            env={"PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "HOME": temporary},
            text=True, capture_output=True, timeout=30, check=True,
        )
        if args.version not in result.stdout + result.stderr:
            raise RuntimeError(f"Unexpected client version: {result.stdout} {result.stderr}")
    print(f"Bundled {len(copied)} Mach-O files for {args.arch}; relocation test passed.")


if __name__ == "__main__":
    main()
