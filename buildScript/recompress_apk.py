#!/usr/bin/env python3
"""322 包体压缩：APK 条目用 libdeflate 12 级重压后重新对齐签名。

背景：321 加 NaiveProxy（Cronet）后 arm64 包 20.4MB -> 25.1MB。
AGP 打包 deflate 约 6 级；libdeflate 12 级对二进制实测比 zlib 6 级
再小约 4-5%（本地对 python3/libc 两个 .so 实测 4.3-4.9%），
APK 里 deflate 内容约 23MB，预计省约 1MB。

做法拆两步、两个进程：
  rewrite 步（无 secret 环境变量）：逐条目重写 zip（stored
    条目保持 stored，如 resources.arsc；deflated 条目重压；
    去掉旧签名文件），产未签名中间包 + 元信息清单。第三方
    deflate 原生代码只在本步 import，本步不带任何签名
    secret 环境变量，且启动时主动清掉环境里可能残留的
    secret 变量再 import。
  sign 步（带 secret、纯标准库）：zipalign 4 对齐，apksigner
    用同一 keystore 重签（v1+v2+v3，与 AGP 默认一致），验签 +
    条目 CRC 对照全过且确实更小，才原子替换原包。本步永不
    import deflate。期望 CRC 集由本步自己读原包 infolist
    生成，不信 rewrite 步写的清单（清单只留元信息）——
    中间包被换过条目，对照原包当场露馅。
隔离口径说诚实：两步在同一台 runner 上先后跑，拆进程
只防第三方原生代码在同进程里顺手读到签名 secret 环境
变量，防不住先行进程植入（它完全可以在 runner 上留
后门、改中间包甚至原包；keystore 文件此时也已落盘）。
主要防线是工作流里 deflate wheel 的版本 + --require-
hashes 钉死，拆步只是纵深，不是供应链隔离。
中间包/清单就放在原包旁，名字是 <apk>.recompress-unsigned.tmp
与 <apk>.recompress-crc.json，不以 .apk 结尾，发布/验签步的
*.apk 通配不会误收；sign 步无论成败都清掉它们。清单里带原包
SHA-256，sign 步先核对原包未被换过，才签中间包。
任何一步失败都保留原包并打 warning——压缩是优化项，
不能让它挡住发版；原包本身已签名，后面的验签步照常把关。

凭据（仅 sign 步）：环境变量 LOCAL_PROPERTIES（base64 的
properties，与 Helpers.kt 同口径，含 KEYSTORE_PASS/ALIAS_NAME/
ALIAS_PASS），或直接给 KS_PASS/KEY_ALIAS/KEY_PASS。keystore
路径 KS_PATH，默认仓库根 release.keystore。密码只经环境变量
传给 apksigner，不打印。

用法：
  recompress_apk.py rewrite <apk> [<apk>...]   # 无 secret
  recompress_apk.py sign    <apk> [<apk>...]   # 带 secret
不带模式的旧调用已去掉：单进程既 import deflate 又拿 secret
正是要拆掉的形态，不留后门。
"""

import base64
import collections
import hashlib
import json
import os
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib

# deflate 只在 rewrite 步懒加载：sign 步进程里永不 import
# 第三方原生代码。顶层 import 会让两个模式都加载它。
_libdeflate = None
_libdeflate_tried = False

SIGNATURE_SUFFIXES = (".sf", ".rsa", ".dsa", ".ec")

# rewrite 步启动时清掉的 secret 环境变量（工作流本就不给，
# 这里是防误配的纵深：清掉后 deflate 原生代码在进程环境里
# 也读不到）。KS_PATH 只是路径、非 secret，不清。
SECRET_ENV_VARS = (
    "LOCAL_PROPERTIES",
    "KEYSTORE_BASE64",
    "KS_PASS",
    "KEY_ALIAS",
    "KEY_PASS",
)


def load_libdeflate():
    """首次调用才 import deflate；只许 rewrite 路径调用。"""
    global _libdeflate, _libdeflate_tried
    if not _libdeflate_tried:
        _libdeflate_tried = True
        try:
            import deflate as _libdeflate_module
        except ImportError:
            _libdeflate = None
        else:
            _libdeflate = _libdeflate_module
    return _libdeflate


def compress_raw(data: bytes) -> bytes:
    libdeflate = load_libdeflate()
    if libdeflate is not None:
        return libdeflate.deflate_compress(data, 12)
    comp = zlib.compressobj(9, zlib.DEFLATED, -15, 9)
    return comp.compress(data) + comp.flush()


def compressor_name() -> str:
    return "libdeflate 12" if load_libdeflate() else "zlib 9"


def is_signature_entry(name: str) -> bool:
    lower = name.lower()
    if not lower.startswith("meta-inf/") or "/" in lower[len("meta-inf/"):]:
        return False
    base = lower[len("meta-inf/"):]
    return base == "manifest.mf" or base.endswith(SIGNATURE_SUFFIXES)


def unsigned_path(apk: str) -> str:
    return apk + ".recompress-unsigned.tmp"


def manifest_path(apk: str) -> str:
    return apk + ".recompress-crc.json"


def remove_intermediates(apk: str) -> None:
    for path in (unsigned_path(apk), manifest_path(apk)):
        try:
            os.unlink(path)
        except OSError:
            pass


def sha256_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def rewrite_zip(src_path: str, dst_path: str) -> None:
    """重写 zip（去掉签名条目，其余条目内容原样）。

    读条目用 zin.open(info) 按 ZipInfo 读本条，
    zin.read(名字) 对同名条目只会读到最后一个。期望
    CRC 集不在这里产出：sign 步自己读原包生成，不信
    本步写下的任何对照数据。
    """
    central = []
    with zipfile.ZipFile(src_path) as zin, open(dst_path, "wb") as out:
        for info in zin.infolist():
            if is_signature_entry(info.filename):
                continue
            if info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                raise ValueError(f"unsupported compress type {info.compress_type}: {info.filename}")
            with zin.open(info) as entry:
                data = entry.read()
            crc = zlib.crc32(data) & 0xFFFFFFFF
            if crc != info.CRC:
                raise ValueError(f"crc mismatch reading {info.filename}")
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


def expected_crcs(apk: str) -> list:
    """sign 步自读原包 infolist 生成期望 (条目名, crc) 集。

    不信 rewrite 步清单里的对照数据：清单若被先行进程
    改过，拿它对照等于拿假账对假货。签名条目除外（重签
    后是新签名文件）。list 不用 dict：同名条目按个数计，
    丢了/重了都看得出来。
    """
    with zipfile.ZipFile(apk) as z:
        return [(i.filename, i.CRC) for i in z.infolist()
                if not is_signature_entry(i.filename)]


def verify_entries(path: str, expected_crcs: list) -> None:
    """条目 (名, crc) 多重集对照：同名条目按个数计，不互相覆盖。"""
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        if bad is not None:
            raise ValueError(f"testzip failed at {bad}")
        actual = [(i.filename, i.CRC) for i in z.infolist()
                  if not is_signature_entry(i.filename)]
    expected_counter = collections.Counter(
        (name, crc) for name, crc in expected_crcs)
    actual_counter = collections.Counter(actual)
    if actual_counter != expected_counter:
        missing = sum((expected_counter - actual_counter).values())
        extra = sum((actual_counter - expected_counter).values())
        raise ValueError(
            "entry set / crc mismatch after recompress "
            f"(expected {len(expected_crcs)} entries, got {len(actual)}; "
            f"{missing} missing, {extra} extra)")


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


def rewrite_one(apk: str) -> None:
    """无 secret 环境变量步：重压出未签名中间包 + 元信息清单。

    清单只留元信息（原包 hash/大小/压缩器），不带条目
    CRC 对照数据——那由 sign 步自读原包生成。
    """
    try:
        rewrite_zip(apk, unsigned_path(apk))
        manifest = {
            "version": 1,
            "apk_sha256": sha256_file(apk),
            "apk_size": os.path.getsize(apk),
            "compressor": compressor_name(),
        }
        with open(manifest_path(apk), "w", encoding="utf-8") as fh:
            json.dump(manifest, fh)
        print(f"{apk}: rewritten unsigned "
              f"{manifest['apk_size']} -> "
              f"{os.path.getsize(unsigned_path(apk))} bytes "
              f"({manifest['compressor']}, awaiting sign step)")
    except BaseException:
        # 半成品/旧中间包都清掉，sign 步不会误签残留文件。
        remove_intermediates(apk)
        raise


def sign_one(apk: str) -> None:
    """带 secret 步（纯标准库）：对齐、重签、验签、对照、替换。

    无论成败都清掉中间包与清单；任何失败都抛给调用方打
    warning 并保留原包。
    """
    try:
        unsigned = unsigned_path(apk)
        if not os.path.isfile(unsigned) or not os.path.isfile(manifest_path(apk)):
            raise FileNotFoundError(
                "unsigned intermediate / manifest missing "
                "(rewrite step failed or did not run)")
        with open(manifest_path(apk), encoding="utf-8") as fh:
            manifest = json.load(fh)
        if manifest.get("version") != 1:
            raise ValueError(f"unsupported manifest version {manifest.get('version')!r}")
        # 清单必须对应眼前这个原包：原包被换过就拒绝签旧中间包。
        if (manifest.get("apk_size") != os.path.getsize(apk)
                or manifest.get("apk_sha256") != sha256_file(apk)):
            raise ValueError("manifest does not match current APK, refusing to sign")
        # 期望 CRC 集自读原包生成，不信清单（清单只留
        # 元信息）；中间包先对照原包验过才签，不给被换
        # 过条目的中间包签名，签后再对照一次兜对齐/签名
        # 过程。
        crcs = expected_crcs(apk)
        verify_entries(unsigned, crcs)
        before = os.path.getsize(apk)
        ks_path = os.environ.get("KS_PATH", "release.keystore")
        with tempfile.TemporaryDirectory() as tmp:
            aligned = os.path.join(tmp, "aligned.apk")
            signed = os.path.join(tmp, "signed.apk")
            run([find_tool("zipalign"), "-f", "4", unsigned, aligned])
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
                  f"{manifest.get('compressor', 'unknown')})")
    finally:
        remove_intermediates(apk)


def main(argv: list) -> int:
    if len(argv) < 3 or argv[1] not in ("rewrite", "sign"):
        print("usage: recompress_apk.py rewrite|sign <apk> [<apk>...]",
              file=sys.stderr)
        return 2
    mode, apks = argv[1], argv[2:]
    if mode == "rewrite":
        # 先清 secret 环境再处理（deflate 在处理中才懒加载）：
        # 本步进程里第三方原生代码读不到签名密码。
        for var in SECRET_ENV_VARS:
            os.environ.pop(var, None)
        for apk in apks:
            try:
                rewrite_one(apk)
            except Exception as exc:
                print(f"::warning::recompress rewrite failed for {apk}, keep original: {exc}")
        return 0
    # sign 步：纯标准库，不 import deflate，secret 只进本步。
    try:
        load_credentials()
    except Exception as exc:  # 凭据拿不到就跳过压缩，原包照常发布
        print(f"::warning::recompress skipped, credentials unavailable: {exc}")
        for apk in apks:
            remove_intermediates(apk)
        return 0
    for apk in apks:
        try:
            sign_one(apk)
        except Exception as exc:
            print(f"::warning::recompress sign failed for {apk}, keep original: {exc}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
