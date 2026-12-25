#!/usr/bin/env python3
"""322 包体压缩：APK 条目用 libdeflate 12 级重压后重新对齐签名。

背景：321 加 NaiveProxy（Cronet）后 arm64 包 20.4MB -> 25.1MB。
AGP 打包 deflate 约 6 级；libdeflate 12 级对二进制实测比 zlib 6 级
再小约 4-5%（本地对 python3/libc 两个 .so 实测 4.3-4.9%），
APK 里 deflate 内容约 23MB，预计省约 1MB。

做法：逐条目重写 zip（stored 条目保持 stored，如 resources.arsc；
deflated 条目重压；去掉旧签名文件），zipalign 4 对齐，
apksigner 用同一 keystore 重签（v1+v2+v3，与 AGP 默认一致），
验签 + 条目 CRC 对照全过且确实更小，才替换原包。
任何一步失败都保留原包并打 warning——压缩是优化项，
不能让它挡住发版；原包本身已签名，后面的验签步照常把关。

凭据：环境变量 LOCAL_PROPERTIES（base64 的 properties，与
Helpers.kt 同口径，含 KEYSTORE_PASS/ALIAS_NAME/ALIAS_PASS），
或直接给 KS_PASS/KEY_ALIAS/KEY_PASS。keystore 路径 KS_PATH，
默认仓库根 release.keystore。密码只经环境变量传给 apksigner，
不打印。
"""

import base64
import os
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib

try:
    import deflate as _libdeflate
except ImportError:
    _libdeflate = None

SIGNATURE_SUFFIXES = (".sf", ".rsa", ".dsa", ".ec")


def compress_raw(data: bytes) -> bytes:
    if _libdeflate is not None:
        return _libdeflate.deflate_compress(data, 12)
    comp = zlib.compressobj(9, zlib.DEFLATED, -15, 9)
    return comp.compress(data) + comp.flush()


def is_signature_entry(name: str) -> bool:
    lower = name.lower()
    if not lower.startswith("meta-inf/") or "/" in lower[len("meta-inf/"):]:
        return False
    base = lower[len("meta-inf/"):]
    return base == "manifest.mf" or base.endswith(SIGNATURE_SUFFIXES)


def rewrite_zip(src_path: str, dst_path: str) -> dict:
    """重写 zip，返回 {条目名: crc} 供对照。"""
    crcs = {}
    central = []
    with zipfile.ZipFile(src_path) as zin, open(dst_path, "wb") as out:
        for info in zin.infolist():
            if is_signature_entry(info.filename):
                continue
            if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError(f"unsupported compress type {info.compress_type}: {info.filename}")
            data = zin.read(info.filename)
            crc = zlib.crc32(data) & 0xFFFFFFFF
            if crc != info.CRC:
                raise ValueError(f"crc mismatch reading {info.filename}")
            crcs[info.filename] = crc
            if info.compress_type == zipfile.ZIP_STORED:
                payload = data
            else:
                payload = compress_raw(data)
            name = info.filename.encode("utf-8")
            flags = 0x800 if any(b > 127 for b in name) else 0
            dos_time = (info.date_time[3] << 11) | (info.date_time[4] << 5) | (info.date_time[5] // 2)
            dos_date = ((info.date_time[0] - 1980) << 9) | (info.date_time[1] << 5) | info.date_time[2]
            offset = out.tell()
            out.write(struct.pack(
                "<IHHHHHIIIHH",
                0x04034B50, 20, flags, info.compress_type, dos_time, dos_date,
                crc, len(payload), len(data), len(name), 0,
            ))
            out.write(name)
            out.write(payload)
            central.append((info, flags, dos_time, dos_date, crc, len(payload), len(data), name, offset))
        cd_start = out.tell()
        for info, flags, dos_time, dos_date, crc, comp_size, size, name, offset in central:
            out.write(struct.pack(
                "<IHHHHHHIIIHHHHHII",
                0x02014B50, (info.create_system << 8) | 20, 20, flags,
                info.compress_type, dos_time, dos_date, crc, comp_size, size,
                len(name), 0, 0, 0, 0, info.external_attr, offset,
            ))
            out.write(name)
        out.write(struct.pack(
            "<IHHHHIIH",
            0x06054B50, 0, 0, len(central), len(central),
            out.tell() - cd_start, cd_start, 0,
        ))
    return crcs


def verify_entries(path: str, expected_crcs: dict) -> None:
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        if bad is not None:
            raise ValueError(f"testzip failed at {bad}")
        actual = {i.filename: i.CRC for i in z.infolist()
                  if not is_signature_entry(i.filename)}
    if actual != expected_crcs:
        raise ValueError("entry set / crc mismatch after recompress")


def find_tool(name: str) -> str:
    android_home = os.environ.get("ANDROID_HOME", "")
    build_tools = os.path.join(android_home, "build-tools")
    candidates = []
    if os.path.isdir(build_tools):
        for ver in sorted(os.listdir(build_tools)):
            path = os.path.join(build_tools, ver, name)
            if os.path.isfile(path):
                candidates.append(path)
    if not candidates:
        raise FileNotFoundError(f"{name} not found under {build_tools}")
    return candidates[-1]


def load_credentials() -> None:
    """LOCAL_PROPERTIES（base64 properties） -> KS_PASS/KEY_ALIAS/KEY_PASS 环境变量。"""
    if os.environ.get("KS_PASS"):
        return
    raw_b64 = os.environ.get("LOCAL_PROPERTIES", "")
    if not raw_b64:
        raise ValueError("no LOCAL_PROPERTIES / KS_PASS in env")
    props = {}
    for line in base64.b64decode(raw_b64).decode("utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        props[key.strip()] = value.strip().replace("\\=", "=").replace("\\:", ":").replace("\\\\", "\\")
    os.environ["KS_PASS"] = props["KEYSTORE_PASS"]
    os.environ["KEY_ALIAS"] = props["ALIAS_NAME"]
    os.environ["KEY_PASS"] = props["ALIAS_PASS"]


def run(cmd: list) -> None:
    result = subprocess.run(cmd, stdout=subprocess.DEVNULL,
                            stderr=subprocess.PIPE, text=True)
    if result.returncode != 0:
        # stderr 进异常、最终进 ::warning::：旧写法 check=True
        # 抛的 CalledProcessError 不带 stderr，zipalign/
        # apksigner 为什么失败在日志里完全看不到。压成一行
        # 保 warning 注解完整，截尾防刷屏。密码经 env: 传、
        # 不出现在命令行与 stderr 里。
        detail = " | ".join(
            line.strip() for line in (result.stderr or "").splitlines()
            if line.strip()
        )[-2000:]
        raise RuntimeError(
            f"{os.path.basename(cmd[0])} exited {result.returncode}"
            + (f": {detail}" if detail else "")
        )


def atomic_replace(src: str, dst: str) -> None:
    """同目录临时文件 + os.replace 原子替换 dst。

    旧写法 shutil.move 从系统临时目录跨文件系统拷贝覆盖
    原包，中途崩溃/断电会把原包写坏一半——压缩失败本应
    保留原包。同目录临时文件保证 replace 是同文件系统
    原子改名，要么旧包完整、要么新包完整。临时名不用
    .apk 后缀，残留也不会被发布步的 *.apk 误收。
    """
    dst_dir = os.path.dirname(os.path.abspath(dst))
    fd, tmp = tempfile.mkstemp(dir=dst_dir, prefix=".recompress-",
                               suffix=".tmp")
    try:
        with os.fdopen(fd, "wb") as out, open(src, "rb") as inp:
            shutil.copyfileobj(inp, out)
            out.flush()
            os.fsync(out.fileno())
        os.chmod(tmp, stat.S_IMODE(os.stat(dst).st_mode))
        os.replace(tmp, dst)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


def recompress_one(apk: str) -> None:
    before = os.path.getsize(apk)
    ks_path = os.environ.get("KS_PATH", "release.keystore")
    with tempfile.TemporaryDirectory() as tmp:
        rewritten = os.path.join(tmp, "rewritten.apk")
        aligned = os.path.join(tmp, "aligned.apk")
        signed = os.path.join(tmp, "signed.apk")
        crcs = rewrite_zip(apk, rewritten)
        run([find_tool("zipalign"), "-f", "4", rewritten, aligned])
        run([
            find_tool("apksigner"), "sign",
            "--ks", ks_path,
            "--ks-key-alias", os.environ["KEY_ALIAS"],
            "--ks-pass", "env:KS_PASS",
            "--key-pass", "env:KEY_PASS",
            "--v1-signing-enabled", "true",
            "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true",
            "--v4-signing-enabled", "false",
            "--out", signed, aligned,
        ])
        run([find_tool("apksigner"), "verify", signed])
        run([find_tool("zipalign"), "-c", "4", signed])
        verify_entries(signed, crcs)
        after = os.path.getsize(signed)
        if after >= before:
            print(f"{apk}: recompressed {before} -> {after}, not smaller, keep original")
            return
        atomic_replace(signed, apk)
        print(f"{apk}: {before} -> {after} bytes "
              f"({(before - after) / 1048576:.2f} MiB smaller, "
              f"{'libdeflate 12' if _libdeflate else 'zlib 9'})")


def main(argv: list) -> int:
    apks = argv[1:]
    if not apks:
        print("usage: recompress_apk.py <apk> [<apk>...]", file=sys.stderr)
        return 2
    try:
        load_credentials()
    except Exception as exc:  # 凭据拿不到就跳过压缩，原包照常发布
        print(f"::warning::recompress skipped, credentials unavailable: {exc}")
        return 0
    for apk in apks:
        try:
            recompress_one(apk)
        except Exception as exc:
            print(f"::warning::recompress failed for {apk}, keep original: {exc}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
