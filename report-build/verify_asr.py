# -*- coding: utf-8 -*-
"""Lead 独立复验：本地 ASR 服务的准确性/性能/边界。

不依赖 requests，纯标准库 multipart 上传。
"""
import json
import os
import sys
import time
import urllib.request
import uuid

sys.stdout.reconfigure(encoding="utf-8")

ENDPOINT = "http://127.0.0.1:18080/v1/audio/transcriptions"
FIX = r"D:\project\dsh\research\fixtures"

REF_MEETING = ("各位同事下午好，今天会议主要讨论三件事。第一，本季度销售额比上季度增长了百分之十八。"
               "第二，下周三之前完成新版录音卡的固件测试。第三，张伟负责整理客户反馈，李娜负责准备演示文稿。"
               "请大家明确各自的任务和时间节点。")
REF_SHORT = "收到，明天上午十点在三楼会议室开会。"


def post_file(path, model="sensevoice", timeout=300):
    boundary = "----Leadv" + uuid.uuid4().hex
    name = os.path.basename(path)
    with open(path, "rb") as f:
        data = f.read()
    parts = []
    parts.append(("--" + boundary + "\r\n").encode())
    parts.append(('Content-Disposition: form-data; name="model"\r\n\r\n'.encode() + model.encode() + b"\r\n"))
    parts.append(("--" + boundary + "\r\n").encode())
    parts.append(('Content-Disposition: form-data; name="file"; filename="%s"\r\n' % name).encode())
    parts.append(b"Content-Type: application/octet-stream\r\n\r\n")
    parts.append(data)
    parts.append(b"\r\n")
    parts.append(("--" + boundary + "--\r\n").encode())
    body = b"".join(parts)
    req = urllib.request.Request(ENDPOINT, data=body, method="POST")
    req.add_header("Content-Type", "multipart/form-data; boundary=" + boundary)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8", "replace")
            code = r.status
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        code = e.code
    except Exception as e:
        return None, str(e), time.time() - t0
    return code, raw, time.time() - t0


def norm(s):
    """去掉所有非文字字符（标点/空格），用于 CER 计算。"""
    out = []
    for ch in s:
        if "\u4e00" <= ch <= "\u9fff" or ch.isalnum() or ch.isdigit():
            out.append(ch)
    return "".join(out)


def edit_distance(a, b):
    if len(a) < len(b):
        a, b = b, a
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def cer(ref, hyp):
    r, h = norm(ref), norm(hyp)
    return edit_distance(r, h) / max(len(r), 1), r, h


def main():
    cases = [
        ("TTS 会议 27.2s", os.path.join(FIX, "tts_meeting_zh.wav"), REF_MEETING, 27.224),
        ("TTS 短句", os.path.join(FIX, "tts_short_zh.wav"), REF_SHORT, None),
        ("录音卡 9.2s WAV", os.path.join(FIX, "note20261023-224003.wav"), None, 9.2),
        ("录音卡 裸 Opus", os.path.join(FIX, "note20261023-224003.opus"), None, 9.2),
        ("现场 41s 真人", os.path.join(FIX, "note20261023-004333.wav"), None, 40.96),
    ]
    results = []
    for label, path, ref, dur in cases:
        if not os.path.exists(path):
            print("MISS", path)
            continue
        code, raw, elapsed = post_file(path)
        text = ""
        if code == 200:
            try:
                text = json.loads(raw).get("text", "")
            except Exception:
                text = raw[:200]
        row = {"label": label, "http": code, "elapsed": round(elapsed, 3), "text": text}
        if dur and elapsed:
            row["rtf"] = round(elapsed / dur, 4)
        if ref:
            row["cer"], row["ref_norm"], row["hyp_norm"] = cer(ref, text)
            row["cer"] = round(row["cer"] * 100, 2)
        results.append(row)
        print("=" * 70)
        print(f"[{label}] http={code} elapsed={row['elapsed']}s rtf={row.get('rtf')}")
        print("  文本:", text[:200])
        if ref:
            print(f"  CER={row['cer']}%")
            print("  标准(归一):", row["ref_norm"])
            print("  转写(归一):", row["hyp_norm"])

    # 边界：空文件 / 非音频
    tmp_empty = os.path.join(FIX, "_lead_empty.wav")
    open(tmp_empty, "wb").close()
    tmp_bad = os.path.join(FIX, "_lead_notaudio.txt")
    with open(tmp_bad, "w", encoding="utf-8") as f:
        f.write("this is not audio")
    for label, p in [("空文件", tmp_empty), ("非音频", tmp_bad)]:
        code, raw, elapsed = post_file(p)
        print("=" * 70)
        print(f"[边界 {label}] http={code} elapsed={round(elapsed,3)}s body={raw[:160]}")
        results.append({"label": "边界-" + label, "http": code, "body": raw[:160]})
    for p in (tmp_empty, tmp_bad):
        try:
            os.remove(p)
        except Exception:
            pass

    print("=" * 70)
    print(json.dumps(results, ensure_ascii=False, indent=1))
    out = r"D:\project\dsh\report-build\lead_verify_asr.json"
    with open(out, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=1)
    print("saved:", out)


if __name__ == "__main__":
    main()
