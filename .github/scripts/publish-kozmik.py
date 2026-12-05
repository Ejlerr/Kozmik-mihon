#!/usr/bin/env python3
import gzip
import json
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EXTENSIONS_SOURCE = ROOT.parent / "extensions-source"
sys.path.insert(0, str(EXTENSIONS_SOURCE / ".github" / "scripts"))
from google.protobuf import json_format
import index_pb2

BUILD_ROOT = EXTENSIONS_SOURCE / "src" / "tr" / "kozmik" / "build"
INFO = BUILD_ROOT / "keiyoushi-source-info.json"
APK_DIR = BUILD_ROOT / "outputs" / "apk" / "release"
FINGERPRINT = os.environ["SIGNING_KEY_FINGERPRINT"].replace(":", "").lower()

info = json.loads(INFO.read_text(encoding="utf-8"))
apk_files = list(APK_DIR.glob("*.apk"))
if len(apk_files) != 1:
    raise RuntimeError(f"Expected exactly one release APK, found {len(apk_files)}")
apk = apk_files[0]

tag = f"kozmik-v{info['versionName']}"
apk_url = f"https://github.com/Ejlerr/Kozmik-mihon/releases/download/{tag}/{apk.name}"

source_list = [
    index_pb2.Source(
        id=int(source["id"]),
        name=source["name"],
        language=source["lang"],
        homeUrl=source["baseUrl"],
        mirrorUrls=source.get("mirrorUrls", []),
    )
    for source in info["sources"]
]

extension = index_pb2.Extension(
    name=info["name"],
    packageName=info["packageName"],
    resources=index_pb2.Resources(apkUrl=apk_url),
    extensionLib=info["extensionLib"],
    versionCode=int(info["versionCode"]),
    versionName=info["versionName"],
    contentWarning=int(info["contentWarning"]),
    sources=source_list,
)

index = index_pb2.Index(
    name="Kozmik Çizgi Roman",
    badgeLabel="KOZ",
    signingKey=FINGERPRINT,
    contact=index_pb2.Contact(website="https://github.com/Ejlerr/Kozmik-mihon"),
    extensionList=index_pb2.ExtensionList(extensions=[extension]),
)

(ROOT / "index.pb").write_bytes(gzip.compress(index.SerializeToString(deterministic=True), mtime=0))
(ROOT / "index.json").write_text(
    json_format.MessageToJson(index, preserving_proto_field_name=True) + "\n",
    encoding="utf-8",
)
repo = {
    "index_v2": "https://raw.githubusercontent.com/Ejlerr/Kozmik-mihon/main/index.pb",
    "meta": {
        "name": "Kozmik Çizgi Roman",
        "website": "https://github.com/Ejlerr/Kozmik-mihon",
        "signingKeyFingerprint": FINGERPRINT,
    },
}
(ROOT / "repo.json").write_text(json.dumps(repo, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

def gh(*args, check=True):
    return subprocess.run(["gh", *args], check=check, text=True, capture_output=True)

if gh("release", "view", tag, check=False).returncode == 0:
    gh("release", "upload", tag, str(apk), "--clobber")
else:
    gh("release", "create", tag, str(apk), "--title", f"Kozmik Çizgi Roman {info['versionName']}", "--notes", "Mihon extension release.")

subprocess.run(["git", "config", "user.name", "Kozmik Extension Bot"], cwd=ROOT, check=True)
subprocess.run(["git", "config", "user.email", "164650531+Ejlerr@users.noreply.github.com"], cwd=ROOT, check=True)
subprocess.run(["git", "add", "repo.json", "index.pb", "index.json"], cwd=ROOT, check=True)
changed = subprocess.run(["git", "diff", "--cached", "--quiet"], cwd=ROOT)
if changed.returncode != 0:
    subprocess.run(["git", "commit", "-m", f"Publish Kozmik extension {info['versionName']}"], cwd=ROOT, check=True)
    subprocess.run(["git", "push", "origin", "HEAD:main"], cwd=ROOT, check=True)
print(f"Published {info['name']} {info['versionName']} as {tag}")
