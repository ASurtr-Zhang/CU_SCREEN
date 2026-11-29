#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""CUSO4_CH586M 发布镜像工具 (B8-OTA)

两个子命令:
  app    把 MRS 生成的原始 app hex 规范化成**连续镜像** (空洞填 0x00),
         打补丁 app descriptor (0x4100: image_size + image_crc32), 输出:
           · 规范化 app hex  (APP 的 IntelHex.kt 解析后与 flash 内容逐字节一致)
           · app bin
           · manifest json (尺寸/CRC/md5, 供上板清单与报告引用)
  merge  把 bootloader hex (0x0000~0x3FFF) 与规范化 app hex (0x4000+) 合并,
         校验地址不重叠/覆盖完整, 输出烧录座一次写入的 merged hex。

为什么必须规范化:
  MRS 的原始 hex 只包含有内容的记录, 段间空洞不落盘。APP 的 IntelHex.kt
  (只读, 不改) 把空洞补 0x00; 而烧录座烧原始 hex 时空洞保持 0xFF。
  两者对不上, descriptor CRC 在 OTA 后就会失配。这里把镜像补成连续字节
  (空洞 0x00) 并重新生成 hex, 使"烧录座烧的"与"APP 传的"完全一致。

为什么 descriptor 要打补丁:
  Bootloader 在没有任何 Data-Flash 元数据时, 只能靠 0x4100 的描述符判断
  内部应用是否完整。描述符含自己的镜像尺寸和 CRC, 构建后才能算出来,
  所以在 hex 上打补丁; 源码里两个字段是 0。

约束 (与 User/config.h / User/ota_meta.h 同源, 工具启动时校验):
  APP_FLASH_BASE   = 0x4000
  APP_FLASH_LIMIT  = 0x70000 (432KB 应用区)
  FLASH_OTA_START  = 0x000000
  FLASH_OTA_BACKUP = 0x040000 (暂存区 256KB 上限)
  APP_DESC_ADDR    = 0x4100, 32B
"""

import argparse
import hashlib
import json
import os
import re
import sys
import zlib

# 与 C 侧契约 (启动时用 config.h / ota_meta.h 校验, 不一致直接报错)
APP_BASE = 0x4000
APP_LIMIT = 0x70000
APP_MAX = APP_LIMIT - APP_BASE                 # 0x6C000 / 432KB
FLASH_OTA_START = 0x000000
FLASH_OTA_BACKUP = 0x040000
STAGE_MAX = FLASH_OTA_BACKUP - FLASH_OTA_START  # 0x40000 / 256KB
BOOT_SIZE = 0x4000

APP_DESC_ADDR = 0x4100
APP_DESC_REL = APP_DESC_ADDR - APP_BASE        # 0x100
APP_DESC_SIZE = 32
APP_DESC_MAGIC = 0x41504432                    # "APD2"
APP_DESC_VER = 1
APP_DESC_OFF_FW_VER = 6
APP_DESC_OFF_SIZE = 8
APP_DESC_OFF_CRC = 12

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def fail(msg):
    sys.stderr.write("[x] %s\n" % msg)
    sys.exit(1)


def info(msg):
    sys.stdout.write("[ok] %s\n" % msg)


def md5_file(path):
    h = hashlib.md5()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest().upper()


def u32le(b, off):
    return (b[off] | (b[off + 1] << 8) | (b[off + 2] << 16) | (b[off + 3] << 24))


def u32be(b, off):
    return (b[off] << 24) | (b[off + 1] << 16) | (b[off + 2] << 8) | b[off + 3]


def put32be(b, off, v):
    b[off] = (v >> 24) & 0xFF
    b[off + 1] = (v >> 16) & 0xFF
    b[off + 2] = (v >> 8) & 0xFF
    b[off + 3] = v & 0xFF


def read_define(text, name):
    m = re.search(r"^\s*#define\s+%s\s+([^\s/]+)" % re.escape(name), text, re.M)
    if not m:
        fail("找不到 #define %s (检查 config.h / ota_meta.h)" % name)
    raw = m.group(1).strip().rstrip("uUlL")
    try:
        return int(raw, 0)
    except ValueError:
        fail("无法解析 #define %s = %r" % (name, raw))


def check_c_contract():
    cfg_path = os.path.join(ROOT, "User", "config.h")
    meta_path = os.path.join(ROOT, "User", "ota_meta.h")
    if not os.path.exists(cfg_path) or not os.path.exists(meta_path):
        fail("找不到 User/config.h 或 User/ota_meta.h (工具必须放在仓库 tools/ 下)")
    with open(cfg_path, "r", encoding="utf-8") as f:
        cfg = f.read()
    with open(meta_path, "r", encoding="utf-8") as f:
        meta = f.read()

    checks = [
        ("APP_FLASH_BASE", read_define(cfg, "APP_FLASH_BASE"), APP_BASE),
        ("APP_FLASH_LIMIT", read_define(cfg, "APP_FLASH_LIMIT"), APP_LIMIT),
        ("FLASH_OTA_START", read_define(cfg, "FLASH_OTA_START"), FLASH_OTA_START),
        ("FLASH_OTA_BACKUP", read_define(cfg, "FLASH_OTA_BACKUP"), FLASH_OTA_BACKUP),
        ("BOOT_FLASH_SIZE", read_define(cfg, "BOOT_FLASH_SIZE"), BOOT_SIZE),
        ("APP_DESC_ADDR", read_define(meta, "APP_DESC_ADDR"), APP_DESC_ADDR),
        ("APP_DESC_SIZE", read_define(meta, "APP_DESC_SIZE"), APP_DESC_SIZE),
        ("APP_DESC_OFF_SIZE", read_define(meta, "APP_DESC_OFF_SIZE"), APP_DESC_OFF_SIZE),
        ("APP_DESC_OFF_CRC", read_define(meta, "APP_DESC_OFF_CRC"), APP_DESC_OFF_CRC),
        ("APP_DESC_MAGIC", read_define(meta, "APP_DESC_MAGIC"), APP_DESC_MAGIC),
        ("APP_DESC_VER", read_define(meta, "APP_DESC_VER"), APP_DESC_VER),
    ]
    for name, got, want in checks:
        if got != want:
            fail("%s 漂移: C 侧 0x%X / 工具 0x%X; 先同步 config.h、ota_meta.h、"
                 "Ld/Link.ld、Boot/boot_ota.c 再出 hex" % (name, got, want))
    info("C 侧布局契约校验通过 (APP 0x%X..0x%X, OTA 暂存上限 0x%X)"
         % (APP_BASE, APP_LIMIT, STAGE_MAX))


# ---------------------------------------------------------------------------
# Intel HEX
# ---------------------------------------------------------------------------
def parse_hex(path):
    if not os.path.exists(path):
        fail("文件不存在: %s" % path)
    mem = {}
    ext = 0
    saw_eof = False
    with open(path, "r", encoding="ascii", errors="strict") as f:
        for line_no, raw in enumerate(f, 1):
            line = raw.strip()
            if not line:
                continue
            if saw_eof:
                break
            if not line.startswith(":"):
                fail("%s:%d 不是以 ':' 开头" % (path, line_no))
            try:
                b = bytes.fromhex(line[1:])
            except ValueError:
                fail("%s:%d 含非十六进制字符" % (path, line_no))
            if len(b) < 5:
                fail("%s:%d 记录过短" % (path, line_no))
            if len(b) != b[0] + 5:
                fail("%s:%d 长度字段不符" % (path, line_no))
            if (sum(b) & 0xFF) != 0:
                fail("%s:%d 校验和不符" % (path, line_no))

            addr = (b[1] << 8) | b[2]
            typ = b[3]
            data = b[4:4 + b[0]]
            if typ == 0x00:
                base = ext + addr
                for i, v in enumerate(data):
                    mem[base + i] = v
            elif typ == 0x01:
                saw_eof = True
            elif typ == 0x02:
                if len(data) != 2:
                    fail("%s:%d 02 记录长度必须为 2" % (path, line_no))
                ext = ((data[0] << 8) | data[1]) << 4
            elif typ == 0x04:
                if len(data) != 2:
                    fail("%s:%d 04 记录长度必须为 2" % (path, line_no))
                ext = ((data[0] << 8) | data[1]) << 16
            elif typ in (0x03, 0x05):
                pass
            else:
                fail("%s:%d 不支持的记录类型 0x%02X" % (path, line_no, typ))
    if not saw_eof:
        fail("%s 缺少文件结束记录 (:00000001FF)" % path)
    if not mem:
        fail("%s 没有任何数据记录" % path)
    return mem


def write_hex(path, base, data):
    """把连续 data 写成 Intel HEX, 起始地址 base。"""
    lines = []
    ext = -1
    off = 0
    while off < len(data):
        chunk = data[off:off + 16]
        addr = base + off
        hi = (addr >> 16) & 0xFFFF
        if hi != ext:
            rec = bytes([0x02, 0x00, 0x00, 0x04, (hi >> 8) & 0xFF, hi & 0xFF])
            cs = (-sum(rec)) & 0xFF
            lines.append(":" + rec.hex().upper() + "%02X" % cs)
            ext = hi
        low = addr & 0xFFFF
        rec = bytes([len(chunk), (low >> 8) & 0xFF, low & 0xFF, 0x00]) + chunk
        cs = (-sum(rec)) & 0xFF
        lines.append(":" + rec.hex().upper() + "%02X" % cs)
        off += len(chunk)
    lines.append(":00000001FF")
    with open(path, "w", encoding="ascii", newline="\n") as f:
        f.write("\n".join(lines) + "\n")


def write_bin(path, data):
    with open(path, "wb") as f:
        f.write(data)


# ---------------------------------------------------------------------------
# app 规范化 + descriptor 打补丁
# ---------------------------------------------------------------------------
def verify_desc(image, label):
    if len(image) < APP_DESC_REL + APP_DESC_SIZE:
        fail("%s 镜像太短, 放不下 descriptor" % label)
    d = image[APP_DESC_REL:APP_DESC_REL + APP_DESC_SIZE]
    magic = u32be(d, 0)
    ver = (d[4] << 8) | d[5]
    fwver = (d[APP_DESC_OFF_FW_VER] << 8) | d[APP_DESC_OFF_FW_VER + 1]
    size = u32be(d, APP_DESC_OFF_SIZE)
    crc = u32be(d, APP_DESC_OFF_CRC)
    if magic != APP_DESC_MAGIC:
        fail("%s descriptor magic=0x%08X, 期望 0x%08X (镜像不是从 0x4000 链接的?)"
             % (label, magic, APP_DESC_MAGIC))
    if ver != APP_DESC_VER:
        fail("%s descriptor ver=%d, 期望 %d" % (label, ver, APP_DESC_VER))
    if size != len(image):
        fail("%s descriptor image_size=%d, 实际镜像=%d" % (label, size, len(image)))
    z = bytearray(image)
    z[APP_DESC_REL + APP_DESC_OFF_CRC:APP_DESC_REL + APP_DESC_OFF_CRC + 4] = b"\x00\x00\x00\x00"
    if (zlib.crc32(z) & 0xFFFFFFFF) != crc:
        fail("%s descriptor CRC=0x%08X 与实际内容不符" % (label, crc))
    return fwver, size, crc


def cmd_app(args):
    check_c_contract()
    raw = parse_hex(args.input)
    lo = min(raw.keys())
    hi = max(raw.keys()) + 1
    if lo != APP_BASE:
        fail("app hex 最低地址=0x%X, 期望 0x%X; 先确认 Ld/Link.ld 的 ORIGIN"
             % (lo, APP_BASE))
    if hi > APP_LIMIT:
        fail("app hex 最高地址=0x%X 越过 APP_FLASH_LIMIT=0x%X" % (hi, APP_LIMIT))

    span = (hi - APP_BASE + 3) & ~3
    if span > APP_MAX:
        fail("app 镜像 %d B 超过应用区上限 %d B" % (span, APP_MAX))
    if span > STAGE_MAX:
        fail("app 镜像 %d B 超过 OTA 暂存区上限 %d B。\n"
             "    必须先把 config.h 的 FLASH_OTA_BACKUP 后移到 0x080000 并同步改\n"
             "    Ld/BootLink.ld、boot_ota.c、mk_image.py, 不能只改这里。"
             % (span, STAGE_MAX))

    image = bytearray(span)          # 空洞填 0x00, 与 APP IntelHex.kt 的 ByteArray 一致
    for a, v in raw.items():
        rel = a - APP_BASE
        if rel < 0 or rel >= span:
            fail("app hex 地址 0x%X 超出镜像范围" % a)
        image[rel] = v

    # ---- descriptor 打补丁 ----
    d = image[APP_DESC_REL:APP_DESC_REL + APP_DESC_SIZE]
    if u32be(d, 0) != APP_DESC_MAGIC:
        fail("0x%X 处不是 app descriptor (magic=0x%08X); 确认 .app_desc 段在 .init 里"
             % (APP_DESC_ADDR, u32be(d, 0)))
    fwver = (d[APP_DESC_OFF_FW_VER] << 8) | d[APP_DESC_OFF_FW_VER + 1]
    put32be(image, APP_DESC_REL + APP_DESC_OFF_SIZE, span)
    image[APP_DESC_REL + APP_DESC_OFF_CRC:
          APP_DESC_REL + APP_DESC_OFF_CRC + 4] = b"\x00\x00\x00\x00"
    desc_crc = zlib.crc32(image) & 0xFFFFFFFF
    put32be(image, APP_DESC_REL + APP_DESC_OFF_CRC, desc_crc)
    ota_crc = zlib.crc32(image) & 0xFFFFFFFF

    # 打补丁后再自检一遍 (尺寸/CRC/CRC 字段归零口径)
    fwver2, size2, crc2 = verify_desc(image, "app(patched)")
    if fwver2 != fwver or size2 != span or crc2 != desc_crc:
        fail("descriptor 打补丁后自检失败")

    # ---- 输出 ----
    out_dir = os.path.dirname(os.path.abspath(args.out))
    if out_dir and not os.path.isdir(out_dir):
        os.makedirs(out_dir)
    write_hex(args.out, APP_BASE, image)
    hex_md5 = md5_file(args.out)
    hex_size = os.path.getsize(args.out)

    bin_path = args.bin
    if bin_path:
        bdir = os.path.dirname(os.path.abspath(bin_path))
        if bdir and not os.path.isdir(bdir):
            os.makedirs(bdir)
        write_bin(bin_path, image)

    manifest = {
        "kind": "app",
        "input_hex": os.path.abspath(args.input),
        "input_hex_md5": md5_file(args.input),
        "app_hex": os.path.abspath(args.out),
        "app_hex_size": hex_size,
        "app_hex_md5": hex_md5,
        "image_base": "0x%08X" % APP_BASE,
        "image_size": span,
        "image_size_hex": "0x%X" % span,
        "image_end": "0x%08X" % (APP_BASE + span),
        "fw_version_u16": "0x%04X" % fwver,
        "desc_crc32": "0x%08X" % desc_crc,
        "ota_crc32": "0x%08X" % ota_crc,
    }
    if bin_path:
        manifest["app_bin"] = os.path.abspath(bin_path)
        manifest["app_bin_size"] = os.path.getsize(bin_path)
        manifest["app_bin_md5"] = md5_file(bin_path)
    if args.manifest:
        with open(args.manifest, "w", encoding="utf-8", newline="\n") as f:
            json.dump(manifest, f, indent=2, ensure_ascii=False)
            f.write("\n")

    info("app 镜像: %d B (0x%X), 地址 [0x%X, 0x%X), fw=0x%04X"
         % (span, span, APP_BASE, APP_BASE + span, fwver))
    info("app descriptor CRC32 = 0x%08X, OTA 整包 CRC32 = 0x%08X"
         % (desc_crc, ota_crc))
    info("app hex: %s  %d B  md5=%s" % (os.path.abspath(args.out), hex_size, hex_md5))
    if bin_path:
        info("app bin: %s  %d B  md5=%s"
             % (os.path.abspath(bin_path), os.path.getsize(bin_path),
                md5_file(bin_path)))


# ---------------------------------------------------------------------------
# merge
# ---------------------------------------------------------------------------
def cmd_merge(args):
    check_c_contract()
    boot = parse_hex(args.boot)
    app = parse_hex(args.app)

    boot_lo, boot_hi = min(boot.keys()), max(boot.keys()) + 1
    app_lo, app_hi = min(app.keys()), max(app.keys()) + 1
    if boot_lo != 0:
        fail("boot hex 最低地址=0x%X, 期望 0x0" % boot_lo)
    if boot_hi > BOOT_SIZE:
        fail("boot hex 最高地址=0x%X 越过 16KB bootloader 区" % boot_hi)
    if app_lo != APP_BASE:
        fail("app hex 最低地址=0x%X, 期望 0x%X" % (app_lo, APP_BASE))
    if app_hi > APP_LIMIT:
        fail("app hex 最高地址=0x%X 越过 APP_FLASH_LIMIT" % app_hi)
    if boot_hi > app_lo:
        fail("地址重叠: boot 结束 0x%X > app 起点 0x%X" % (boot_hi, app_lo))

    # app 必须连续 (规范化产物); 不连续说明传错了文件
    for a in range(app_lo, app_hi):
        if a not in app:
            fail("app hex 在 0x%X 处有空洞; 请用 `mk_image.py app` 的产物" % a)

    boot_bytes = bytearray([0xFF]) * BOOT_SIZE
    for a, v in boot.items():
        if a >= BOOT_SIZE:
            fail("boot hex 含 0x%X (超出 0x0000~0x3FFF)" % a)
        boot_bytes[a] = v
    app_bytes = bytes(app[a] for a in range(app_lo, app_hi))

    fwver, size, desc_crc = verify_desc(app_bytes, "app")
    merged = bytes(boot_bytes) + app_bytes

    out_dir = os.path.dirname(os.path.abspath(args.out))
    if out_dir and not os.path.isdir(out_dir):
        os.makedirs(out_dir)
    write_hex(args.out, 0, merged)
    if args.bin:
        write_bin(args.bin, merged)

    manifest = {
        "kind": "merged",
        "boot_hex": os.path.abspath(args.boot),
        "boot_hex_size": os.path.getsize(args.boot),
        "boot_hex_md5": md5_file(args.boot),
        "boot_used_bytes": len(boot),
        "boot_fill_ff_bytes": BOOT_SIZE - len(boot),
        "app_hex": os.path.abspath(args.app),
        "app_hex_size": os.path.getsize(args.app),
        "app_hex_md5": md5_file(args.app),
        "merged_hex": os.path.abspath(args.out),
        "merged_hex_size": os.path.getsize(args.out),
        "merged_hex_md5": md5_file(args.out),
        "image_base": "0x%08X" % APP_BASE,
        "image_size": size,
        "image_end": "0x%08X" % (APP_BASE + size),
        "fw_version_u16": "0x%04X" % fwver,
        "desc_crc32": "0x%08X" % desc_crc,
        "range_boot": "[0x00000000, 0x00003FFF]",
        "range_app": "[0x%08X, 0x%08X)" % (APP_BASE, APP_BASE + size),
        "overlap": False,
        "coverage_complete": True,
    }
    if args.bin:
        manifest["merged_bin"] = os.path.abspath(args.bin)
        manifest["merged_bin_size"] = os.path.getsize(args.bin)
        manifest["merged_bin_md5"] = md5_file(args.bin)
    if args.manifest:
        with open(args.manifest, "w", encoding="utf-8", newline="\n") as f:
            json.dump(manifest, f, indent=2, ensure_ascii=False)
            f.write("\n")

    info("合并镜像: boot [0x0000,0x%04X) 数据 %d B + 0xFF 填充 %d B; app [0x%X,0x%X) %d B"
         % (boot_hi, len(boot), BOOT_SIZE - len(boot), APP_BASE, APP_BASE + size, size))
    info("地址不重叠: OK; 覆盖完整: boot 0x0000~0x3FFF + app 0x4000~0x%X"
         % (APP_BASE + size - 1))
    info("merged hex: %s  %d B  md5=%s"
         % (os.path.abspath(args.out), os.path.getsize(args.out),
            md5_file(args.out)))
    if args.bin:
        info("merged bin: %s  %d B  md5=%s"
             % (os.path.abspath(args.bin), os.path.getsize(args.bin),
                md5_file(args.bin)))


def main():
    ap = argparse.ArgumentParser(description="CUSO4_CH586M app/merged hex builder")
    sub = ap.add_subparsers(dest="cmd", required=True)

    a = sub.add_parser("app", help="规范化 app hex + 打 descriptor 补丁")
    a.add_argument("--in", dest="input", required=True, help="MRS 原始 app hex")
    a.add_argument("--out", required=True, help="输出规范化 app hex")
    a.add_argument("--bin", default=None, help="可选输出 app bin")
    a.add_argument("--manifest", default=None, help="可选输出 manifest json")
    a.set_defaults(func=cmd_app)

    m = sub.add_parser("merge", help="合并 bootloader + app hex")
    m.add_argument("--boot", required=True, help="bootloader hex (0x0000~0x3FFF)")
    m.add_argument("--app", required=True, help="规范化 app hex (0x4000+)")
    m.add_argument("--out", required=True, help="输出 merged hex")
    m.add_argument("--bin", default=None, help="可选输出 merged bin")
    m.add_argument("--manifest", default=None, help="可选输出 manifest json")
    m.set_defaults(func=cmd_merge)

    args = ap.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
