"""真录音卡验收脚本（安全模式：绝不动用户已有录音）。

两个阶段：

  A) 导入阶段（auto_delete=False）——对真实插着的录音卡跑发现/分组/复制校验/
     转写，**不删除卡上任何文件**：
         <venv>\\python.exe tools/usb_realcard_check.py --phase import
     默认输出到系统临时目录；可用 --out 指定。--keep 保留输出便于人工检查。

  B) 删除阶段（auto_delete=True）——为保护用户数据，**不**对卡根 record/ 开自动
     删除；而是在同一块真实可移动盘上建独立测试目录（默认 E:\\_usbtest），把
     指定的测试录音复制进去，让服务以该目录为“卡根”跑真实 FAT32 上的复制 +
     校验 + 删除，并断言用户原始文件（--protect）逐个仍在、SHA-256 未变：
         <venv>\\python.exe tools/usb_realcard_check.py --phase delete
     跑完自动清理 E:\\_usbtest。

退出码：0 = 全部断言通过；1 = 有失败项（此时请人工检查卡上文件）。
"""

import argparse
import hashlib
import json
import shutil
import sys
import tempfile
import time
from pathlib import Path

DESKTOP = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(DESKTOP))

from recorder import usb_import as U  # noqa: E402

#: 用户原始录音（绝不能删除/改动）——按需用 --protect 覆盖
PROTECTED_STEMS = ("note20261023-224003",)
#: 本轮验收用的测试文件（可删除）
TEST_STEMS = ("note20261113-191500", "note20261113-191501")
#: TTS 测试音频的期望文本（用于校验真 ASR 转写质量；数字 10/十 均可）
TTS_STEM = "note20261113-191501"
TTS_EXPECT = (("明天",), ("10", "十"), ("三楼",), ("会议室",))


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def snapshot(paths):
    """{path_str: (size, mtime_ns, sha256)}"""
    out = {}
    for p in paths:
        st = p.stat()
        out[str(p)] = (st.st_size, st.st_mtime_ns, sha256_file(p))
    return out


def diff_snapshot(before, after):
    problems = []
    for k, v in before.items():
        if k not in after:
            problems.append(f"文件消失：{k}")
        elif after[k] != v:
            problems.append(f"文件被改动：{k}")
    return problems


def checks_reporter():
    results = []

    def check(name, ok, detail=""):
        results.append((name, bool(ok), detail))
        print(f"{'PASS' if ok else 'FAIL'}  {name}"
              + (f"  —— {detail}" if detail else ""), flush=True)
        return bool(ok)

    return check, results


def drain_transcribe(svc, timeout=600.0, on_item=None):
    """同步驱动转写队列（真实 ASR 可能较慢，默认 10 分钟）。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        item = svc._next_ready_item()
        if item is None:
            if svc.pending_count() == 0:
                return
            time.sleep(0.2)
            continue
        svc._run_transcribe(item)
        if on_item:
            on_item(item)


def phase_import(args, check):
    out = Path(args.out).resolve() if args.out else \
        Path(tempfile.mkdtemp(prefix="usb-realcard-import-"))
    out.mkdir(parents=True, exist_ok=True)
    print(f"输出目录：{out}")
    print(f"检测到的可移动磁盘：{[str(d) for d in U.list_removable_drives()]}")

    # 记录用户数据快照（跑前）
    card_root = None
    for d in U.list_removable_drives():
        if U.is_recording_card(d):
            card_root = d
            break
    if card_root is None:
        check("发现插着的录音卡", False, "未检测到 record/ 目录的可移动盘")
        return 1
    rec_dir = card_root / "record"
    user_files = [p for p in rec_dir.iterdir()
                  if p.is_file() and p.stem in PROTECTED_STEMS]
    before = snapshot(user_files)
    check("发现插着的录音卡", True, f"{card_root}（用户文件 {len(before)} 个）")

    cfg = U.UsbConfig(
        enabled=True, auto_delete=False,          # ← 安全：本阶段不删除
        auto_transcribe=True, archive_by_date=False,
        poll_interval=1.0, asr_base_url=args.asr,
        asr_timeout=180.0, max_retries=2,
        retry_base_delay=2.0, retry_max_delay=10.0, fallback_local_asr=False)
    events = []
    svc = U.UsbImportService(out, config=cfg, event_cb=events.append)
    try:
        t0 = time.time()
        summary = svc.scan_once()
        print("扫描摘要：" + json.dumps(
            {k: v for k, v in summary.items() if k != "cards"},
            ensure_ascii=False))
        for c in summary["cards"]:
            print("卡信息：" + json.dumps(c, ensure_ascii=False))

        check("识别到录音卡且盘符正确", summary["card_present"]
              and summary["cards"]
              and summary["cards"][0]["drive"] == str(card_root),
              f"cards={summary['cards']}")
        check("按 basename 分组出 3 条录音", summary.get("recordings") == 3,
              f"recordings={summary.get('recordings')}")
        check("导入 3 条录音（5 个文件）", len(summary["imported"]) == 3,
              f"imported={summary['imported']}")
        check("auto_delete=False：未删除任何卡上文件",
              summary["deleted"] == 0, f"deleted={summary['deleted']}")

        # 复制完整性：本地每个音频 vs 卡上同源文件
        local_audio = sorted(list(out.glob("*.wav")) + list(out.glob("*.opus")))
        check("本地落盘 5 个音频文件", len(local_audio) == 5,
              f"files={[p.name for p in local_audio]}")
        sha_ok = True
        for p in local_audio:
            src = rec_dir / p.name
            if not src.is_file() or sha256_file(p) != sha256_file(src):
                sha_ok = False
        check("本地副本 SHA-256 与卡上源一致", sha_ok)

        # 真实 ASR 转写
        print("\n开始真实 ASR 转写（可能较慢）…", flush=True)
        drain_transcribe(svc)
        check("转写队列清空", svc.pending_count() == 0,
              f"pending={svc.pending_count()}")
        txts = sorted(out.glob("*.txt"))
        check("生成 3 个同名 .txt", len(txts) == 3,
              f"txt={[p.name for p in txts]}")

        # TTS 文本校验（每组至少命中一个同义词，如“10”/“十”）
        tts_txt = out / f"{TTS_STEM}.txt"
        tts_text = tts_txt.read_text(encoding="utf-8").strip() \
            if tts_txt.is_file() else ""
        missing = ["/".join(group) for group in TTS_EXPECT
                   if not any(w in tts_text for w in group)]
        check("TTS 录音转写含关键内容", not missing,
              f"缺少 {missing}；文本={tts_text!r}")

        # 每条录音的 txt/meta 概览
        print("\n转写产物：")
        for a in sorted(out.glob("*.wav")):
            txt = a.with_suffix(".txt")
            meta_p = a.with_suffix(".meta.json")
            meta = {}
            if meta_p.is_file():
                meta = json.loads(meta_p.read_text(encoding="utf-8"))
            print(f"  - {a.name}: status={meta.get('status')}"
                  f", chars={meta.get('text_length')}"
                  f", model={meta.get('model')}"
                  f", txt={txt.read_text(encoding='utf-8').strip()[:60]!r}"
                  if txt.is_file() else
                  f"  - {a.name}: status={meta.get('status')}（无 txt）")

        # 用户数据安全断言
        after = snapshot(user_files)
        problems = diff_snapshot(before, after)
        check("用户原始录音未被删除/改动", not problems,
              "；".join(problems) or f"{len(before)} 个文件 SHA-256 未变")
        remain = sorted(p.name for p in rec_dir.iterdir() if p.is_file())
        check("E:\\record 下所有文件仍在（含测试文件）",
              len(remain) == 5, f"files={remain}")

        status = svc.status()
        print("\n状态：" + json.dumps(status, ensure_ascii=False)[:1500])
        print("\n历史记录：")
        for r in svc.history_records(limit=20):
            print("  " + json.dumps(r, ensure_ascii=False)[:300])
        print(f"\n总耗时 {int((time.time() - t0) * 1000)} ms")
        print("输出目录（供人工检查）：" + str(out))
    finally:
        svc.stop(timeout=5)
    return 0


def phase_delete(args, check):
    src_dir = Path(args.src)
    stage = Path(args.stage)
    if not src_dir.is_absolute() or not stage.is_absolute():
        check("参数必须是绝对路径", False)
        return 1
    if not src_dir.is_dir():
        check("源录音目录存在", False, str(src_dir))
        return 1
    if stage.name.lower() in ("record", ""):
        check("测试阶段目录名合法", False, "不能用 record/ 作为阶段目录名")
        return 1
    if stage.exists():
        check("测试阶段目录不存在（避免误删）", False, str(stage))
        return 1

    # 用户数据快照
    rec_dir = src_dir
    user_files = [p for p in rec_dir.iterdir()
                  if p.is_file() and p.stem in PROTECTED_STEMS]
    before = snapshot(user_files)
    check("删除前用户原始录音存在", len(before) == len(
        [p for p in rec_dir.iterdir() if p.stem in PROTECTED_STEMS]),
        f"{len(before)} 个文件")

    # 建阶段卡（在真实可移动盘上）
    stage_rec = stage / "record"
    stage_rec.mkdir(parents=True)
    test_files = []
    for p in rec_dir.iterdir():
        if p.is_file() and p.stem in TEST_STEMS:
            shutil.copy2(p, stage_rec / p.name)
            test_files.append(stage_rec / p.name)
    check("测试文件已复制到真盘阶段目录",
          len(test_files) == 3,
          f"files={[p.name for p in test_files]}")

    out = Path(args.out).resolve() if args.out else \
        Path(tempfile.mkdtemp(prefix="usb-realcard-delete-"))
    out.mkdir(parents=True, exist_ok=True)
    cfg = U.UsbConfig(enabled=True, auto_delete=True,
                      auto_transcribe=False, archive_by_date=False,
                      poll_interval=1.0)
    events = []
    svc = U.UsbImportService(out, config=cfg,
                             drive_provider=lambda: [stage],
                             event_cb=events.append)
    try:
        summary = svc.scan_once()
        print("扫描摘要：" + json.dumps(
            {k: v for k, v in summary.items() if k != "cards"},
            ensure_ascii=False))
        check("阶段卡识别 + 导入 2 条录音（3 个文件）",
              summary.get("recordings") == 2
              and len(summary["imported"]) == 2,
              f"recordings={summary.get('recordings')}, "
              f"imported={summary['imported']}")
        check("真实 FAT32 上删除 3 个测试文件", summary["deleted"] == 3,
              f"deleted={summary['deleted']}")
        left = sorted(p.name for p in stage_rec.iterdir())
        check("阶段卡 record/ 已清空", left == [], f"残留={left}")
        audio_left = sorted(list(out.glob("*.wav")) + list(out.glob("*.opus")))
        check("本地落盘 3 个音频文件", len(audio_left) == 3,
              f"files={[p.name for p in audio_left]}")

        # 用户数据安全断言
        after = snapshot(user_files)
        problems = diff_snapshot(before, after)
        check("用户原始录音未被删除/改动", not problems,
              "；".join(problems) or f"{len(before)} 个文件 SHA-256 未变")
        protect_now = [p.name for p in rec_dir.iterdir()
                       if p.is_file() and p.stem in PROTECTED_STEMS]
        check("受保护录音仍在 E:\\record", len(protect_now) == len(user_files),
              f"files={sorted(protect_now)}")
        remain = sorted(p.name for p in rec_dir.iterdir() if p.is_file())
        print(f"E:\\record 当前文件：{remain}")
        print("\n历史记录：")
        for r in svc.history_records(limit=20):
            print("  " + json.dumps(r, ensure_ascii=False)[:300])
    finally:
        svc.stop(timeout=5)
        # 清理阶段目录（只删我们自己建的）
        try:
            shutil.rmtree(stage)
            print(f"已清理阶段目录：{stage}")
        except OSError as exc:
            print(f"清理阶段目录失败（请手动删除 {stage}）：{exc}")
    return 0


def main():
    parser = argparse.ArgumentParser(description="真录音卡安全验收")
    parser.add_argument("--phase", choices=("import", "delete"),
                        default="import")
    parser.add_argument("--out", default="")
    parser.add_argument("--asr", default="http://127.0.0.1:18080")
    parser.add_argument("--src", default="E:\\record",
                        help="阶段 B：测试文件来源（默认 E:\\record）")
    parser.add_argument("--stage", default="E:\\_usbtest",
                        help="阶段 B：真盘上的独立测试目录（默认 E:\\_usbtest）")
    parser.add_argument("--keep", action="store_true")
    args = parser.parse_args()

    check, results = checks_reporter()
    if args.phase == "import":
        rc = phase_import(args, check)
    else:
        rc = phase_delete(args, check)

    passed = sum(1 for _n, ok, _d in results if ok)
    total = len(results)
    print(f"\n验收结果：{passed}/{total} 通过"
          + ("，全部通过" if passed == total else "，存在失败项"))
    return 0 if (passed == total and rc == 0) else 1


if __name__ == "__main__":
    sys.exit(main())
