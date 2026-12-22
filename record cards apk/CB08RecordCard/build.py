#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""CB08 录音卡 APK 离线构建脚本（aapt2 + javac + d8 + zipalign + apksigner）。

不依赖 Gradle / AndroidX，仅使用 Android 平台框架 API。
"""
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

HOME = Path(os.environ.get("USERPROFILE", "C:/Users/calc48"))
SDK = HOME / "AppData/Local/Android/Sdk"
BUILD_TOOLS = SDK / "build-tools/36.0.0"
PLATFORM = SDK / "platforms/android-37.0/android.jar"
JDK = Path("C:/Program Files/Microsoft/jdk-25.0.2.10-hotspot/bin")

PROJ = Path(__file__).resolve().parent
RES = PROJ / "res"
JAVA = PROJ / "java"
MANIFEST = PROJ / "AndroidManifest.xml"
OUT = PROJ / "output"
WORK = PROJ / ".work"

PKG = "com.cb08.recordcard"
APP_NAME = "CB08RecordCard"

VERSION_CODE = "8"
VERSION_NAME = "1.3.1"

MIN_SDK = "26"
TARGET_SDK = "34"


def run(cmd, **kw):
    print(">>", " ".join(str(c) for c in cmd), flush=True)
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True, **kw)
    if r.stdout.strip():
        print(r.stdout.strip())
    if r.returncode != 0:
        print(r.stderr.strip(), file=sys.stderr)
        raise SystemExit("命令失败 (%d): %s" % (r.returncode, cmd[0]))
    if r.stderr.strip():
        print(r.stderr.strip())


def bat(name):
    """Windows 批处理工具需要用 cmd 调用"""
    p = BUILD_TOOLS / (name + ".bat")
    if p.exists():
        return p
    return BUILD_TOOLS / name


def clean():
    for d in (WORK, OUT):
        if d.exists():
            shutil.rmtree(d)
    WORK.mkdir(parents=True)
    OUT.mkdir(parents=True)


def main():
    clean()

    compiled_res = WORK / "res.zip"
    run([BUILD_TOOLS / "aapt2.exe", "compile", "--dir", RES, "-o", compiled_res])

    gen = WORK / "gen"
    gen.mkdir(parents=True)
    base_apk = WORK / "base.apk"
    run([
        BUILD_TOOLS / "aapt2.exe", "link",
        "-o", base_apk,
        "-I", PLATFORM,
        "--manifest", MANIFEST,
        "--java", gen,
        "--min-sdk-version", MIN_SDK,
        "--target-sdk-version", TARGET_SDK,
        "--version-code", VERSION_CODE,
        "--version-name", VERSION_NAME,
        "--no-version-vectors",
        compiled_res,
    ])

    # javac
    sources = sorted(str(p) for p in JAVA.rglob("*.java"))
    sources += sorted(str(p) for p in gen.rglob("*.java"))
    classes = WORK / "classes"
    classes.mkdir(parents=True)
    classpath = os.pathsep.join([str(PLATFORM)])
    run([
        JDK / "javac.exe",
        "--release", "11",
        "-encoding", "UTF-8",
        "-nowarn",
        "-classpath", classpath,
        "-d", classes,
    ] + sources)

    # d8
    # 逐个 .class 作为参数传参会超出 Windows 命令行长度上限（类一多就报
    # "The command line is too long"），先打成单个 jar 再交给 d8。
    classes_jar = WORK / "classes.jar"
    run([JDK / "jar.exe", "cf", classes_jar, "-C", classes, "."])
    dexdir = WORK / "dex"
    dexdir.mkdir(parents=True)
    run([
        bat("d8"),
        "--release",
        "--min-api", MIN_SDK,
        "--lib", PLATFORM,
        "--output", dexdir,
        classes_jar,
    ])

    # 注入 classes.dex
    unsigned = WORK / "unsigned.apk"
    with zipfile.ZipFile(base_apk, "r") as zin, zipfile.ZipFile(unsigned, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            zout.writestr(item, zin.read(item.filename))
        zout.write(dexdir / "classes.dex", "classes.dex")

    # zipalign
    aligned = WORK / "aligned.apk"
    run([BUILD_TOOLS / "zipalign.exe", "-f", "-p", "4", unsigned, aligned])

    # keystore（固定密钥库，保证后续版本可覆盖安装；不参与 clean）
    # 口令不再硬编码在脚本里（S-05）：优先读环境变量，便于交付时把密钥库与口令移出版本库。
    ksdir = PROJ / "keystore"
    ksdir.mkdir(parents=True, exist_ok=True)
    ks = ksdir / "cb08.jks"
    ks_pass = os.environ.get("CB08_KS_PASS", "cb08pass")
    key_alias = os.environ.get("CB08_KEY_ALIAS", "cb08key")
    if os.environ.get("CB08_KS_PASS") is None:
        print(">> 提示：未设置 CB08_KS_PASS，使用内置开发口令（仅适用于本地调试，正式发布请改用私有密钥库）")
    if not ks.exists():
        run([
            JDK / "keytool.exe", "-genkeypair", "-v",
            "-keystore", ks,
            "-alias", key_alias,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", "10950",
            "-storepass", ks_pass,
            "-keypass", ks_pass,
            "-dname", "CN=CB08 RecordCard, OU=App, O=CB08, L=Chengdu, ST=Sichuan, C=CN",
        ])
    else:
        print(">> 复用已有密钥库:", ks)

    signed = OUT / (APP_NAME + ".apk")
    run([
        bat("apksigner"), "sign",
        "--ks", ks,
        "--ks-key-alias", key_alias,
        "--ks-pass", "pass:" + ks_pass,
        "--key-pass", "pass:" + ks_pass,
        # minSdk 26 ≥ 24，APK Signature Scheme v2/v3 已足够，无需 v1（JAR 签名）
        "--v1-signing-enabled", "false",
        "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true",
        "--v4-signing-enabled", "false",
        "--out", signed,
        aligned,
    ])
    run([bat("apksigner"), "verify", "--print-certs", signed])

    size = signed.stat().st_size
    print("\n构建成功：%s  (%.2f MB)" % (signed, size / 1024 / 1024))


if __name__ == "__main__":
    main()
