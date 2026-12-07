"""Select PR checks from a merge-base diff without exporting filenames."""

import argparse
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
from typing import NamedTuple


COMPOSE_FILE = re.compile(r"(?:docker-)?compose(?:[.-].+)?\.ya?ml", re.IGNORECASE)
COMMIT_SHA = re.compile(r"(?:[0-9a-f]{40}|[0-9a-f]{64})", re.IGNORECASE)
FRONTEND_FILES = {
    ".nvmrc", "index.html", "package.json", "package-lock.json", "eslint.config.js",
    "playwright.config.ts", "tsconfig.json", "vite.config.ts", "vitest.config.ts",
}
GRADLE_FILES = {"build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "gradle.properties"}


class CheckSelection(NamedTuple):
    frontend: bool
    backend: bool
    compose: bool
    reason: str


def classify_path(path: str) -> str:
    parts = PurePosixPath(path).parts
    name = parts[-1].lower()

    if COMPOSE_FILE.fullmatch(name):
        return "compose"
    if (parts[0] in {".github", "config-repo", "scripts"}
            or name == "dockerfile" or name.startswith("dockerfile.")
            or name.endswith((".dockerfile", ".dockerignore")) or name == "nginx.conf"):
        return "shared"
    if path == "README.md" or (parts[0] == "Docs" and name.endswith((".md", ".mmd", ".svg"))):
        return "docs"
    if parts[0] == "frontend" and len(parts) >= 2:
        if len(parts) == 2 and parts[1] in FRONTEND_FILES:
            return "frontend"
        if len(parts) >= 3 and parts[1] in {"src", "e2e"}:
            return "frontend"
    if path in GRADLE_FILES | {"gradlew", "gradlew.bat"} or path.startswith("gradle/wrapper/"):
        return "backend"
    if parts[0] in {"services", "infrastructure"} and len(parts) >= 3:
        if parts[2] == "src" or (len(parts) == 3 and parts[2] in GRADLE_FILES):
            return "backend"
    return "shared"


def select_checks(paths: list[str]) -> CheckSelection:
    if not paths:
        return CheckSelection(True, True, True, "empty-diff")

    scopes = {classify_path(path) for path in paths}
    if "compose" in scopes:
        return CheckSelection(True, True, True, "compose-changed")
    if "shared" in scopes:
        return CheckSelection(True, True, False, "shared-or-unclassified")

    frontend = "frontend" in scopes
    backend = "backend" in scopes
    reasons = {
        (False, False): "docs-only",
        (True, False): "frontend-only",
        (False, True): "backend-only",
        (True, True): "frontend-and-backend",
    }
    return CheckSelection(frontend, backend, False, reasons[frontend, backend])


def changed_paths(base: str, head: str) -> tuple[str, list[str]]:
    if not COMMIT_SHA.fullmatch(base) or not COMMIT_SHA.fullmatch(head):
        raise ValueError("Expected full commit SHAs for the PR base and head")

    merge_base = subprocess.check_output(["git", "merge-base", base, head]).decode("ascii").strip()
    # Report renames as deletions and additions so both paths affect selection.
    raw_paths = subprocess.check_output([
        "git", "diff", "--no-renames", "--name-only", "-z", merge_base, head, "--",
    ])
    paths = [path.decode("utf-8", errors="surrogateescape") for path in raw_paths.split(b"\0") if path]
    return merge_base, paths


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="")
    parser.add_argument("--head", default="")
    args = parser.parse_args()

    try:
        merge_base, paths = changed_paths(args.base, args.head)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        print(f"PR comparison unavailable. Running all default checks and Compose config. {error}")
        selection = CheckSelection(True, True, True, "comparison-unavailable")
    else:
        selection = select_checks(paths)

    output = (
        f"frontend={str(selection.frontend).lower()}\n"
        f"backend={str(selection.backend).lower()}\n"
        f"compose={str(selection.compose).lower()}\n"
        f"reason={selection.reason}\n"
    )
    print(output, end="", flush=True)
    if output_path := os.environ.get("GITHUB_OUTPUT"):
        with Path(output_path).open("a", encoding="utf-8", newline="\n") as output_file:
            output_file.write(output)

    if selection.reason == "docs-only":
        return subprocess.run(["git", "diff", "--check", merge_base, args.head, "--"]).returncode
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
