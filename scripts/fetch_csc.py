#!/usr/bin/env python3
"""
在 GitHub Actions 打包阶段自动准备离线语音二遍纠错小模型：
1. 从 Maven Central 拉取与 app/libs/sherpa-onnx.aar 兼容的 onnxruntime-android AAR，
   始终保持 sherpa-onnx.aar 原封不动（杜绝替换 libonnxruntime.so 破坏 SenseVoice 语音引擎），仅从 onnxruntime-android.aar 剔除重复原生库。
2. 从 HuggingFace 拉取公开中文拼写纠错模型 shibing624/macbert4csc-base-chinese，
   导出 ONNX (opset 14, dynamic_axes, dynamo=False) 并做动态 INT8 量化，
   生成 app/src/main/assets/csc/csc_model.int8.onnx 与 vocab.txt。
3. 使用 onnxruntime 进行真实中文纠错冒烟验证，确认无 NaN/崩溃后才放行打包。
"""

import inspect
import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
import traceback
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
LIBS_DIR = os.path.join(ROOT_DIR, "app", "libs")
CSC_ASSETS_DIR = os.path.join(ROOT_DIR, "app", "src", "main", "assets", "csc")
MODEL_ID = os.environ.get("CSC_MODEL_ID", "shibing624/macbert4csc-base-chinese")
MAVEN_META_URL = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/maven-metadata.xml"
MAVEN_AAR_FMT = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/{ver}/onnxruntime-android-{ver}.aar"


def ver_tuple(v):
    return tuple(int(p) for p in v.split("."))


def download_file(url, dest_path):
    print(f"[fetch_csc] Downloading {url} -> {dest_path}")
    cmd = ["curl", "-L", "--fail", "--retry", "4", "--retry-delay", "3", "-o", dest_path, url]
    subprocess.run(cmd, check=True)
    size_mb = os.path.getsize(dest_path) / (1024 * 1024)
    print(f"[fetch_csc] Downloaded {os.path.basename(dest_path)} ({size_mb:.2f} MB)")


def detect_ort_version_in_so(so_bytes, so_path):
    try:
        out = subprocess.check_output(["readelf", "-d", so_path], text=True, stderr=subprocess.DEVNULL)
        for line in out.splitlines():
            if "SONAME" in line or "NEEDED" in line:
                print(f"[fetch_csc]   {line.strip()}")
    except Exception:
        pass

    vers_text = ""
    try:
        vers_text = subprocess.check_output(["readelf", "-V", so_path], text=True, stderr=subprocess.DEVNULL)
        for line in vers_text.splitlines():
            if "VERS_" in line:
                print(f"[fetch_csc]   {line.strip()}")
    except Exception:
        pass

    candidates = {}
    for m in re.finditer(rb"libonnxruntime\.so\.(1\.\d{1,2}\.\d{1,2})", so_bytes):
        v = m.group(1).decode("ascii")
        candidates[v] = candidates.get(v, 0) + 20
    for m in re.finditer(r"VERS_(1\.\d{1,2}\.\d{1,2})", vers_text):
        v = m.group(1)
        candidates[v] = candidates.get(v, 0) + 15
    for m in re.finditer(rb"onnxruntime[-_ /]v?(1\.(?:1[4-9]|2\d|3\d)\.\d{1,2})(?![\d.])", so_bytes, re.I):
        v = m.group(1).decode("ascii")
        candidates[v] = candidates.get(v, 0) + 10

    if not candidates:
        print("[fetch_csc] No high-confidence ORT version string found in sherpa-onnx libonnxruntime.so")
        return None
    ranked = sorted(candidates.items(), key=lambda kv: (kv[1], ver_tuple(kv[0])), reverse=True)
    print(f"[fetch_csc] Detected ORT version candidates in sherpa-onnx: {ranked[:5]}")
    return ranked[0][0]


def choose_maven_ort_version(sherpa_ort_ver):
    req = urllib.request.Request(MAVEN_META_URL, headers={"User-Agent": "MiaoxieIME-Builder/1.0"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        xml_data = resp.read()
    root = ET.fromstring(xml_data)
    versions = []
    for node in root.findall("./versioning/versions/version"):
        v = (node.text or "").strip()
        if re.fullmatch(r"\d+\.\d+\.\d+", v):
            versions.append(v)
    if not versions:
        raise RuntimeError("No stable onnxruntime-android versions found on Maven Central")
    versions.sort(key=ver_tuple)
    print(f"[fetch_csc] Maven ORT range: {versions[0]} .. {versions[-1]} (total {len(versions)})")

    if sherpa_ort_ver:
        if sherpa_ort_ver in versions:
            return sherpa_ort_ver
        target_t = ver_tuple(sherpa_ort_ver)
        # 严格优先 <= sherpa ORT 版本：保持 sherpa-onnx 自带 libonnxruntime.so 不动，
        # 确保 libonnxruntime4j_jni.so 只请求 sherpa ORT 支持的 C API 版本
        le = [v for v in versions if ver_tuple(v) <= target_t]
        if le:
            return le[-1]
    # 无法可靠检测时回退到长期兼容的 1.17.1 基线（ORT C API 向后兼容更高版本 libonnxruntime.so）
    if "1.17.1" in versions:
        return "1.17.1"
    v17 = [v for v in versions if v.startswith("1.17.")]
    if v17:
        return v17[-1]
    return versions[0]


def audit_ort_jni_symbols(sherpa_ort_so_path, ort_jni_so_path):
    try:
        ort_syms_out = subprocess.check_output(
            ["readelf", "-Ws", "--dyn-syms", sherpa_ort_so_path], text=True, stderr=subprocess.DEVNULL
        )
        exported = set()
        for line in ort_syms_out.splitlines():
            parts = line.split()
            if len(parts) >= 8 and parts[6] != "UND" and parts[4] in ("GLOBAL", "WEAK"):
                sym = parts[7].split("@")[0]
                if sym:
                    exported.add(sym)

        jni_syms_out = subprocess.check_output(
            ["readelf", "-Ws", "--dyn-syms", ort_jni_so_path], text=True, stderr=subprocess.DEVNULL
        )
        missing_ort = []
        for line in jni_syms_out.splitlines():
            parts = line.split()
            if len(parts) >= 8 and parts[6] == "UND":
                sym = parts[7].split("@")[0]
                if sym.startswith("Ort") and sym not in exported:
                    missing_ort.append(sym)
        if missing_ort:
            print(f"[fetch_csc] WARN: libonnxruntime4j_jni.so needs Ort* symbols missing in sherpa libonnxruntime.so: {missing_ort}")
        else:
            print("[fetch_csc] Symbol audit OK: all Ort* symbols required by libonnxruntime4j_jni.so are exported by sherpa libonnxruntime.so.")
    except Exception as e:
        print(f"[fetch_csc] Symbol audit skipped ({e})")


def rewrite_aar_excluding(aar_path, excluded_entries):
    tmp_path = aar_path + ".dedup.tmp"
    removed = []
    with zipfile.ZipFile(aar_path, "r") as zin, zipfile.ZipFile(tmp_path, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            if item.filename in excluded_entries:
                removed.append(item.filename)
                continue
            zout.writestr(item.filename, zin.read(item.filename), compress_type=zipfile.ZIP_DEFLATED)
    os.replace(tmp_path, aar_path)
    print(f"[fetch_csc] Removed duplicates from {os.path.basename(aar_path)}: {removed}")


def list_class_names(aar_path):
    with zipfile.ZipFile(aar_path, "r") as zf:
        if "classes.jar" not in zf.namelist():
            return set()
        jar_bytes = zf.read("classes.jar")
    with zipfile.ZipFile(io.BytesIO(jar_bytes), "r") as jf:
        return {n for n in jf.namelist() if n.endswith(".class") and not n.startswith("META-INF/")}


def fetch_and_dedup_ort_aar():
    os.makedirs(LIBS_DIR, exist_ok=True)
    sherpa_aar = os.path.join(LIBS_DIR, "sherpa-onnx.aar")
    ort_aar = os.path.join(LIBS_DIR, "onnxruntime-android.aar")

    sherpa_sos = set()
    sherpa_ort_ver = None
    if os.path.exists(sherpa_aar):
        with tempfile.TemporaryDirectory() as td:
            with zipfile.ZipFile(sherpa_aar, "r") as zf:
                sherpa_sos = {n for n in zf.namelist() if n.startswith("jni/") and n.endswith(".so")}
                print(f"[fetch_csc] sherpa-onnx.aar native libs: {sorted(sherpa_sos)}")
                arm64_ort = "jni/arm64-v8a/libonnxruntime.so"
                arm64_jni = "jni/arm64-v8a/libsherpa-onnx-jni.so"
                if arm64_ort in zf.namelist():
                    p_ort = os.path.join(td, "libonnxruntime.so")
                    so_bytes = zf.read(arm64_ort)
                    with open(p_ort, "wb") as f:
                        f.write(so_bytes)
                    sherpa_ort_ver = detect_ort_version_in_so(so_bytes, p_ort)
                if arm64_jni in zf.namelist():
                    p_jni = os.path.join(td, "libsherpa-onnx-jni.so")
                    with open(p_jni, "wb") as f:
                        f.write(zf.read(arm64_jni))
                    try:
                        out = subprocess.check_output(["readelf", "-d", p_jni], text=True, stderr=subprocess.DEVNULL)
                        print("[fetch_csc] libsherpa-onnx-jni.so DT_NEEDED:")
                        for line in out.splitlines():
                            if "NEEDED" in line:
                                print(f"  {line.strip()}")
                    except Exception:
                        pass

    chosen_ver = choose_maven_ort_version(sherpa_ort_ver)
    print(f"[fetch_csc] Chosen onnxruntime-android version: {chosen_ver} (sherpa detected: {sherpa_ort_ver})")
    download_file(MAVEN_AAR_FMT.format(ver=chosen_ver), ort_aar)

    with zipfile.ZipFile(ort_aar, "r") as zf:
        ort_sos = {n for n in zf.namelist() if n.startswith("jni/") and n.endswith(".so")}
        print(f"[fetch_csc] onnxruntime-android.aar native libs: {sorted(ort_sos)}")
        assert "jni/arm64-v8a/libonnxruntime4j_jni.so" in ort_sos, "Missing libonnxruntime4j_jni.so!"
        assert "jni/arm64-v8a/libonnxruntime.so" in ort_sos, "Missing libonnxruntime.so!"
        if "classes.jar" in zf.namelist():
            with zipfile.ZipFile(io.BytesIO(zf.read("classes.jar")), "r") as jf:
                classes = set(jf.namelist())
                for req_cls in (
                    "ai/onnxruntime/OrtEnvironment.class",
                    "ai/onnxruntime/OrtSession.class",
                    "ai/onnxruntime/OnnxTensor.class",
                ):
                    assert req_cls in classes, f"Missing {req_cls} in onnxruntime-android.aar!"

    # 铁律：永远不修改 app/libs/sherpa-onnx.aar，始终保留其自带的 libonnxruntime.so！
    # 这样 SenseVoice 离线语音引擎与 v1.0.35 完全一致，杜绝任何替换 SO 引发的初始化失败。
    overlap_sos = sorted(sherpa_sos & ort_sos)
    if overlap_sos:
        print(f"[fetch_csc] Overlapping native libs detected: {overlap_sos}")
        print("[fetch_csc] Keeping sherpa-onnx.aar 100% untouched; removing overlaps from onnxruntime-android.aar only.")
        rewrite_aar_excluding(ort_aar, set(overlap_sos))

    # 诊断：核对 libonnxruntime4j_jni.so 的 Ort* 符号是否全部由 sherpa 自带的 libonnxruntime.so 导出
    if os.path.exists(sherpa_aar):
        with tempfile.TemporaryDirectory() as td:
            with zipfile.ZipFile(sherpa_aar, "r") as zf_s, zipfile.ZipFile(ort_aar, "r") as zf_o:
                s_entry = "jni/arm64-v8a/libonnxruntime.so"
                o_entry = "jni/arm64-v8a/libonnxruntime4j_jni.so"
                if s_entry in zf_s.namelist() and o_entry in zf_o.namelist():
                    p_s = os.path.join(td, "sherpa_libonnxruntime.so")
                    p_o = os.path.join(td, "libonnxruntime4j_jni.so")
                    with open(p_s, "wb") as fs:
                        fs.write(zf_s.read(s_entry))
                    with open(p_o, "wb") as fo:
                        fo.write(zf_o.read(o_entry))
                    audit_ort_jni_symbols(p_s, p_o)

    seen_so = {}
    seen_cls = {}
    for fn in sorted(os.listdir(LIBS_DIR)):
        if not fn.endswith(".aar"):
            continue
        p = os.path.join(LIBS_DIR, fn)
        with zipfile.ZipFile(p, "r") as zf:
            for n in zf.namelist():
                if n.startswith("jni/") and n.endswith(".so"):
                    if n in seen_so:
                        raise RuntimeError(f"Duplicate native lib {n} in {seen_so[n]} and {fn}!")
                    seen_so[n] = fn
        for cls in list_class_names(p):
            if cls in seen_cls:
                raise RuntimeError(f"Duplicate class {cls} in {seen_cls[cls]} and {fn}!")
            seen_cls[cls] = fn
    print(f"[fetch_csc] AAR dedup verified cleanly! Total unique native libs: {len(seen_so)}")


def ensure_python_export_deps():
    print("[fetch_csc] Installing CPU PyTorch + Transformers + ONNX + ONNXRuntime...")
    subprocess.run(
        [sys.executable, "-m", "pip", "install", "--no-cache-dir", "--quiet",
         "--index-url", "https://download.pytorch.org/whl/cpu", "torch"],
        check=True,
    )
    subprocess.run(
        [sys.executable, "-m", "pip", "install", "--no-cache-dir", "--quiet",
         "transformers>=4.40,<5", "onnx>=1.14", "onnxruntime>=1.18", "numpy<3"],
        check=True,
    )


def smoke_test_onnx(model_path, tokenizer, label):
    import numpy as np
    import onnxruntime as ort

    sess = ort.InferenceSession(model_path, providers=["CPUExecutionProvider"])
    input_names = [inp.name for inp in sess.get_inputs()]
    print(f"[fetch_csc] [{label}] inputs={input_names}, outputs={[o.name for o in sess.get_outputs()]}")

    tests = [
        "降格便宜，界面优美，物美价廉。",
        "待街私人APP定制，降格便宜，界面优美，物美价廉。",
        "今天天气真不错，我们去吃饭吧。",
    ]
    for s in tests:
        enc = tokenizer(s, return_tensors="np", add_special_tokens=True)
        feed = {}
        for name in input_names:
            if name in enc:
                feed[name] = enc[name].astype(np.int64)
            elif name == "token_type_ids":
                feed[name] = np.zeros_like(enc["input_ids"], dtype=np.int64)
        logits = sess.run(None, feed)[0]
        if not np.isfinite(logits).all():
            raise RuntimeError(f"[{label}] Non-finite logits detected on '{s}'")
        pred_ids = np.argmax(logits[0], axis=-1)
        tokens = tokenizer.convert_ids_to_tokens(pred_ids[1:-1])
        pred_text = "".join(t[2:] if t.startswith("##") else t for t in tokens)
        print(f"[fetch_csc] [{label}] IN : {s}")
        print(f"[fetch_csc] [{label}] OUT: {pred_text}")


def export_macbert_csc_int8():
    os.makedirs(CSC_ASSETS_DIR, exist_ok=True)
    int8_path = os.path.join(CSC_ASSETS_DIR, "csc_model.int8.onnx")
    vocab_path = os.path.join(CSC_ASSETS_DIR, "vocab.txt")

    ensure_python_export_deps()

    import torch
    from transformers import AutoModelForMaskedLM, AutoTokenizer, BertForMaskedLM, BertTokenizer
    from onnxruntime.quantization import QuantType, quantize_dynamic

    hf_token = os.environ.get("HF_TOKEN") or None
    print(f"[fetch_csc] Loading HuggingFace model: {MODEL_ID} ...")
    try:
        tokenizer = AutoTokenizer.from_pretrained(MODEL_ID, token=hf_token)
        model = AutoModelForMaskedLM.from_pretrained(MODEL_ID, token=hf_token)
    except Exception as e:
        print(f"[fetch_csc] AutoLoader fallback ({e}), using BertTokenizer/BertForMaskedLM...")
        tokenizer = BertTokenizer.from_pretrained(MODEL_ID, token=hf_token)
        model = BertForMaskedLM.from_pretrained(MODEL_ID, token=hf_token)

    model.eval()
    model.cpu()

    saved = tokenizer.save_vocabulary(CSC_ASSETS_DIR)
    print(f"[fetch_csc] Saved vocabulary files: {saved}")
    if not os.path.exists(vocab_path):
        for sp in saved:
            if sp and os.path.exists(sp) and os.path.basename(sp) == "vocab.txt":
                shutil.copy2(sp, vocab_path)
    assert os.path.exists(vocab_path), "vocab.txt missing after save_vocabulary!"
    with open(vocab_path, "r", encoding="utf-8") as vf:
        v_lines = vf.read().splitlines()
    print(f"[fetch_csc] vocab.txt entries={len(v_lines)}, model.vocab_size={model.config.vocab_size}")
    assert len(v_lines) >= 20000, f"vocab.txt unexpectedly small: {len(v_lines)}"

    class LogitsOnlyWrapper(torch.nn.Module):
        def __init__(self, inner):
            super().__init__()
            self.inner = inner

        def forward(self, input_ids, attention_mask, token_type_ids):
            out = self.inner(
                input_ids=input_ids,
                attention_mask=attention_mask,
                token_type_ids=token_type_ids,
            )
            return out.logits

    wrapper = LogitsOnlyWrapper(model)
    wrapper.eval()

    dummy_text = "今天天气真不错，价格便宜。"
    enc = tokenizer(dummy_text, return_tensors="pt", add_special_tokens=True)
    input_ids = enc["input_ids"].long()
    attention_mask = enc["attention_mask"].long()
    token_type_ids = enc.get("token_type_ids", torch.zeros_like(input_ids)).long()

    with tempfile.TemporaryDirectory() as td:
        fp32_path = os.path.join(td, "csc_fp32.onnx")
        export_kwargs = dict(
            input_names=["input_ids", "attention_mask", "token_type_ids"],
            output_names=["logits"],
            dynamic_axes={
                "input_ids": {0: "batch", 1: "seq"},
                "attention_mask": {0: "batch", 1: "seq"},
                "token_type_ids": {0: "batch", 1: "seq"},
                "logits": {0: "batch", 1: "seq"},
            },
            opset_version=14,
            do_constant_folding=True,
        )
        if "dynamo" in inspect.signature(torch.onnx.export).parameters:
            export_kwargs["dynamo"] = False

        print("[fetch_csc] Exporting FP32 ONNX (opset 14, legacy TorchScript exporter)...")
        with torch.no_grad():
            torch.onnx.export(wrapper, (input_ids, attention_mask, token_type_ids), fp32_path, **export_kwargs)
        fp32_mb = os.path.getsize(fp32_path) / (1024 * 1024)
        print(f"[fetch_csc] Exported FP32 ONNX: {fp32_mb:.2f} MB")

        smoke_test_onnx(fp32_path, tokenizer, "FP32")

        quant_ok = False
        for q_name, q_type in [("QUInt8", QuantType.QUInt8), ("QInt8", QuantType.QInt8)]:
            try:
                print(f"[fetch_csc] Quantizing dynamic INT8 ({q_name}, MatMul)...")
                if os.path.exists(int8_path):
                    os.remove(int8_path)
                quantize_dynamic(
                    model_input=fp32_path,
                    model_output=int8_path,
                    op_types_to_quantize=["MatMul"],
                    weight_type=q_type,
                )
                smoke_test_onnx(int8_path, tokenizer, f"INT8-{q_name}")
                quant_ok = True
                break
            except Exception as e:
                print(f"[fetch_csc] Warn: INT8-{q_name} failed ({e})")
                traceback.print_exc()

        if not quant_ok:
            raise RuntimeError("Both QUInt8 and QInt8 dynamic quantization failed!")

    i8_mb = os.path.getsize(int8_path) / (1024 * 1024)
    v_kb = os.path.getsize(vocab_path) / 1024
    print(f"[fetch_csc] Ready: csc_model.int8.onnx ({i8_mb:.2f} MB), vocab.txt ({v_kb:.1f} KB)")


def main():
    fetch_and_dedup_ort_aar()
    export_macbert_csc_int8()
    print("[fetch_csc] All offline CSC ONNX assets prepared!")


if __name__ == "__main__":
    main()
