#!/usr/bin/env python3
"""Updates ios_app/altstore-source.json for a tagged Release (.ipa)."""
import datetime
import json
import os
import sys


def main():
    if len(sys.argv) < 5:
        print("Usage: update_altstore_source.py <version> <tag> <ipa_path> <download_url> [notes]", file=sys.stderr)
        sys.exit(1)
    version, tag, ipa_path, download_url = sys.argv[1:5]
    notes = sys.argv[5] if len(sys.argv) >= 6 else f"MJGate iOS / iPadOS {version}"
    size = os.path.getsize(ipa_path)
    today = datetime.date.today().isoformat()

    source_path = os.path.join("ios_app", "altstore-source.json")
    with open(source_path, "r", encoding="utf-8") as f:
        data = json.load(f)

    app = data["apps"][0]
    new_entry = {
        "version": version,
        "date": today,
        "localizedDescription": notes[:1000],
        "downloadURL": download_url,
        "size": size,
        "minOSVersion": "17.0",
    }
    versions = [v for v in app.get("versions", []) if v.get("version") != version]
    versions.insert(0, new_entry)
    app["versions"] = versions
    app["version"] = version
    app["versionDate"] = today
    app["downloadURL"] = download_url
    app["size"] = size

    with open(source_path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
        f.write("\n")
    print(f"Updated {source_path} for {tag} ({size} bytes).")


if __name__ == "__main__":
    main()
