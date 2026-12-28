"""Reject private inputs before distributing source or uploading build reports."""
import pathlib
import re
import subprocess
import sys


def git(*args):
    return subprocess.check_output(["git", *args])


paths = git("ls-files", "-z").decode().strip("\0").split("\0")
for name in paths:
    path = pathlib.PurePosixPath(name)
    lower = name.lower()
    if path.suffix.lower() in {
        ".zip", ".xls", ".xlsx", ".mp4", ".mov", ".webm", ".apk", ".aab",
        ".p12", ".keystore", ".pfx", ".jks", ".key", ".pem", ".log", ".db",
        ".sqlite", ".sqlite3", ".env", ".hprof", ".jpg", ".jpeg", ".heic"
    } or any(token in lower for token in (
        "daytrace_ui_reference", "private-ref/", ".codex-attachments/", ".private/", "local.properties"
    )):
        sys.exit(f"Unexpected private file type or location: {path}")
    if path.suffix.lower() == ".png" and not re.fullmatch(
        r"docs/screens/(api26|jvm)/[a-z0-9-]+\.png", name
    ):
        sys.exit(f"Check screenshot origin: {path}")
    if path.suffix.lower() in {".png", ".jar"}:
        continue
    # Never print a matching line or credential.
    data = git("show", ":" + name)
    if re.search(rb"-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----|"
                 rb"(?:gh[pousr]_[a-zA-Z0-9]{30,}|github_pat_[a-zA-Z0-9_]{40,}|AKIA[A-Z0-9]{16})", data):
        sys.exit(f"Potential secret: {path}")
print(f"Reviewed {len(paths)} tracked paths. Confirm screenshot provenance manually.")
