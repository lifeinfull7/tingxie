#!/usr/bin/env python3
"""
在 GitHub Actions 打包阶段自动拉取：
1. k2-fsa/sherpa-onnx 最新 Android AAR (存入 app/libs/sherpa-onnx.aar)
2. SenseVoice-Small INT8 离线中文语音模型与 tokens.txt (存入 app/src/main/assets/asr/)
打包完成后生成的 APK 本身严格保持零网络权限。
"""

import json
import os
import shutil
import subprocess
import sys
import tarfile
import urllib.request
import zipfile

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
LIBS_DIR = os.path.join(ROOT_DIR, "app", "libs")
ASR_ASSETS_DIR = os.path.join(ROOT_DIR, "app", "src", "main", "assets", "asr")
GITHUB_TOKEN = os.environ.get("GITHUB_TOKEN", "")


def api_get_json(url):
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "PureIME-Builder",
    }
    if GITHUB_TOKEN:
        headers["Authorization"] = f"Bearer {GITHUB_TOKEN}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def download_file(url, dest_path):
    print(f"[fetch_asr] Downloading {url} -> {dest_path}")
    cmd = ["curl", "-L", "--fail", "--retry", "4", "--retry-delay", "3", "-o", dest_path, url]
    if GITHUB_TOKEN and "github.com" in url:
        cmd.insert(1, f"Authorization: Bearer {GITHUB_TOKEN}")
        cmd.insert(1, "-H")
    subprocess.run(cmd, check=True)
    size_mb = os.path.getsize(dest_path) / (1024 * 1024)
    print(f"[fetch_asr] Downloaded {os.path.basename(dest_path)} ({size_mb:.2f} MB)")


def fetch_sherpa_aar():
    os.makedirs(LIBS_DIR, exist_ok=True)
    aar_dest = os.path.join(LIBS_DIR, "sherpa-onnx.aar")

    releases = api_get_json("https://api.github.com/repos/k2-fsa/sherpa-onnx/releases?per_page=50")
    chosen = None

    for rel in releases:
        tag = rel.get("tag_name", "")
        if not tag.startswith("v"):
            continue
        assets = rel.get("assets", [])
        aar_assets = [a for a in assets if a.get("name", "").endswith(".aar")]
        if not aar_assets:
            continue
        # 优先选择标准通用 Android AAR（排除 16kb 专用或子模块专用包）
        def score_asset(a):
            name = a.get("name", "").lower()
            score = 0
            if "sherpa-onnx" in name:
                score += 10
            if "16kb" not in name and "tts" not in name and "vad" not in name:
                score += 5
            if "arm64" in name or ("x86" not in name and "armeabi" not in name):
                score += 2
            return score

        aar_assets.sort(key=score_asset, reverse=True)
        chosen = (tag, aar_assets[0]["name"], aar_assets[0]["browser_download_url"])
        break

    if not chosen:
        raise RuntimeError("No Android .aar asset found in k2-fsa/sherpa-onnx recent releases")

    print(f"[fetch_asr] Selected AAR: release={chosen[0]}, asset={chosen[1]}")
    download_file(chosen[2], aar_dest)

    # 校验 AAR 完整性并打印关键类签名，便于排错
    with zipfile.ZipFile(aar_dest, "r") as zf:
        names = zf.namelist()
        arm64_sos = [n for n in names if "arm64-v8a" in n and n.endswith(".so")]
        print(f"[fetch_asr] AAR arm64-v8a libs: {arm64_sos}")
        if not arm64_sos:
            raise RuntimeError("Downloaded AAR does not contain arm64-v8a native libraries!")
        if "classes.jar" in names:
            jar_tmp = "/tmp/sherpa-classes.jar"
            with open(jar_tmp, "wb") as jf:
                jf.write(zf.read("classes.jar"))
            for cls in [
                "com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig",
                "com.k2fsa.sherpa.onnx.OfflineModelConfig",
                "com.k2fsa.sherpa.onnx.OfflineRecognizerConfig",
                "com.k2fsa.sherpa.onnx.OfflineRecognizer",
            ]:
                res = subprocess.run(["javap", "-cp", jar_tmp, cls], capture_output=True, text=True)
                if res.returncode == 0:
                    print(f"--- javap {cls} ---\n{res.stdout[:1200]}")


def fetch_sensevoice_model():
    os.makedirs(ASR_ASSETS_DIR, exist_ok=True)
    rel = api_get_json("https://api.github.com/repos/k2-fsa/sherpa-onnx/releases/tags/asr-models")
    assets = rel.get("assets", [])

    candidates = [
        a for a in assets
        if "sense-voice" in a.get("name", "").lower() and a.get("name", "").endswith(".tar.bz2")
    ]
    if not candidates:
        raise RuntimeError("No SenseVoice .tar.bz2 model found in asr-models release")

    # 优先选 int8 量化版且包含 zh 的多语/中文版（体积 ~228MB，精度几乎无损，速度快）
    def score_model(a):
        name = a.get("name", "").lower()
        s = 0
        if "int8" in name:
            s += 20
        if "zh" in name:
            s += 10
        if "2024" in name or "2025" in name or "2026" in name:
            s += 5
        return s

    candidates.sort(key=score_model, reverse=True)
    target = candidates[0]
    print(f"[fetch_asr] Selected SenseVoice model: {target['name']}")

    archive_path = "/tmp/sensevoice.tar.bz2"
    download_file(target["browser_download_url"], archive_path)

    model_extracted = False
    tokens_extracted = False
    fallback_onnx_member = None

    with tarfile.open(archive_path, "r:bz2") as tf:
        members = tf.getmembers()
        for m in members:
            bname = os.path.basename(m.name)
            if bname == "model.int8.onnx":
                with tf.extractfile(m) as src, open(os.path.join(ASR_ASSETS_DIR, "model.int8.onnx"), "wb") as dst:
                    shutil.copyfileobj(src, dst)
                model_extracted = True
            elif bname == "model.onnx":
                fallback_onnx_member = m
            elif bname == "tokens.txt":
                with tf.extractfile(m) as src, open(os.path.join(ASR_ASSETS_DIR, "tokens.txt"), "wb") as dst:
                    shutil.copyfileobj(src, dst)
                tokens_extracted = True

        if not model_extracted and fallback_onnx_member is not None:
            with tf.extractfile(fallback_onnx_member) as src, open(os.path.join(ASR_ASSETS_DIR, "model.int8.onnx"), "wb") as dst:
                shutil.copyfileobj(src, dst)
            model_extracted = True

    os.remove(archive_path)

    if not model_extracted or not tokens_extracted:
        raise RuntimeError(f"Extraction incomplete: model={model_extracted}, tokens={tokens_extracted}")

    m_mb = os.path.getsize(os.path.join(ASR_ASSETS_DIR, "model.int8.onnx")) / (1024 * 1024)
    t_kb = os.path.getsize(os.path.join(ASR_ASSETS_DIR, "tokens.txt")) / 1024
    print(f"[fetch_asr] Ready: model.int8.onnx ({m_mb:.2f} MB), tokens.txt ({t_kb:.1f} KB)")


def main():
    fetch_sherpa_aar()
    fetch_sensevoice_model()
    print("[fetch_asr] All offline ASR assets prepared!")


if __name__ == "__main__":
    main()
