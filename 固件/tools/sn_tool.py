#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
sn_tool.py — CUSO4_CH586M 设备身份记录 (SN02 / KEY1) 产线工具

SN 规则（与服务器权威规则 SnRule = app/lib/SnRule.php **逐行等价**）:

  · 8 位定长十进制:  型号位(1) + 流水号(6) + Luhn mod-10 校验位(1)
  · 取值: 1..99999999（允许前导零）
        整数值 0 = **非法哨兵值**（固件读取失败/记录无效时返回 0），不是"首位 0 非法"；
        型号位 0 合法 = 8MB (W25Q64)
  · Luhn: 对**整个 8 位串**，从最右位起、double=false 起步、每步翻转；
          double 时 d*=2，>9 则 -=9；总和 % 10 == 0 才合法
  · compose(model, serial): payload = "%d%06d"，逐个试出校验位
  · 协议里 sn 传**十进制整数**（无前导零）；广播名/显示用 8 位补零

  · **出厂记录 (P7 §5.1-5.3)**:
      SN02  rel 0x7000 / abs 0x77000, 16B:
            [0..3] "SN02" | [4..7] SN u32 BE | [8..9] CRC16(MODBUS) over [0..7]
            | [10..15] reserved = 0
      KEY1  rel 0x4000 / abs 0x74000, 26B:
            [0..3] "KEY1" | [4] ver | [5] alg | [6] key_len(=16) | [7] flags
            | [8..23] key(16B) | [24..25] CRC16(MODBUS) over [0..23]
      flags.bit0 = 写保护 (写完即锁; 改密钥必须整页擦除)
      记录有效 = magic ∧ CRC16 (SN 还要 ∧ Luhn ∧ 型号位已定义 0/1)

  · 固件侧 (User/ble_protocol.c):
      SN_Read() 做完整有效性判定, 无效返回 0; SN_Write() 同样拒绝非法值;
      KEY_Read()/KEY_Write()/KEY_Valid() 只在本模块内部使用;
      **密钥绝不经任何 BLE 帧返回** —— 0x36 只回 key_record_ok。
      0x36 QC 读回应答 14B = sn(4B BE) + uid(8B) + sn_record_ok + key_record_ok。

两种烧录路径:
  A) make-hex      : 生成 SN02 的 Intel HEX (绝对地址 0x77000)，用 WCH-LinkUtility
                     烧 DataFlash。⚠ 先确认工具能编程 DataFlash 区；否则走 B。
     make-key-hex  : 生成 KEY1 的 Intel HEX (绝对地址 0x74000)，同上。
  B) make-hdr      : 生成 sn_provision.h (SN_PROVISION_VALUE)，放到 User/ 重新编译；
     make-key-hdr : 生成 key_provision.h，放到 User/ 重新编译 (只在 KEY1 无效时写一次)。
                     两个头文件都按台生成、**不入库**（.gitignore 已忽略）。
  check            : 校验已生成的 HEX（按 magic 自动识别 SN02 / KEY1；含 CRC/Luhn）。

⚠ 密钥输入只从 `--key-file` 或环境变量 `CUSO4_KEY_HEX` 读取，**不接受命令行位置参数**
  （避免明文进 shell history）。本工具**不打印密钥值**。

用法:
  python sn_tool.py info
  python sn_tool.py compose --model 0 --serial 1
  python sn_tool.py make-hex <SN> [-o SN_<SN>.hex] [--page]
  python sn_tool.py make-hdr <SN> [-o sn_provision.h]
  python sn_tool.py make-key-hex --key-file key.txt [-o KEY1.hex] [--page]
  python sn_tool.py make-key-hdr --key-file key.txt -o User/key_provision.h
  python sn_tool.py check SN_<SN>.hex
"""

import argparse
import os
import re
import sys

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass
try:
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

SN_MAGIC = b"SN02"
KEY_MAGIC = b"KEY1"
DF_BASE = 0x70000              # CH586M DataFlash 绝对基址 (手册表 2-3)
DF_SIZE = 0x8000               # 32KB
DF_END = DF_BASE + DF_SIZE - 1         # 0x77FFF
BOOT_LOAD_ADDR = 0x78000       # 系统 BootLoader 起点 (CH586M; 勿写 >= 此地址)
SN_REL_ADDR = 0x7000           # EEPROM_* API 用的相对地址
SN_ABS_ADDR = DF_BASE + SN_REL_ADDR    # 片上绝对地址 = 0x77000
KEY_REL_ADDR = 0x4000
KEY_ABS_ADDR = DF_BASE + KEY_REL_ADDR  # 0x74000
PAGE_SIZE = 4096               # DataFlash 页 (EEPROM_ERASE 粒度)

SN_REC_SIZE = 16               # SN02 记录
SN_CRC_OFF = 8                 # CRC16 over [0..7]
SN_RESERVED_OFF = 10
KEY_REC_SIZE = 26              # KEY1 记录
KEY_KEY_LEN = 16
KEY_CRC_OFF = 24               # CRC16 over [0..23]
KEY_VER = 1
KEY_ALG_HMAC_MD5 = 1
KEY_FLAG_WRITE_PROTECT = 0x01

# SnRule 常量 (app/lib/SnRule.php:47-55)
SN_LEN = 8                     # SN 总位数
SERIAL_LEN = 6                 # 流水号位数
SN_MIN = 1                     # 0 是非法哨兵值，故从 1 起
SN_MAX = 99999999              # 8 位全 9
SN_INVALID = 0                 # 非法哨兵值
FLAG_TO_CAP = {0: ("8MB", "W25Q64"), 1: ("32MB", "W25Q256")}

# P7 §5.4 公开测试向量 (不是真实设备密钥)

_DIGITS_RE = re.compile(r"[0-9]+")
_HEX_RE = re.compile(r"[0-9A-Fa-f]+")


class SnError(Exception):
    """产线入口拒绝生成/解析时抛出的可读错误。"""


# ===========================================================================
# SnRule 等价实现（逐行对照 app/lib/SnRule.php）
# ===========================================================================

def normalize(sn):
    """归一化为整数；非法返回 None（等价 SnRule::normalize，:61-82）。

    接受 int，或纯 ASCII 数字字符串（允许前导零，如 "<SN>"）。
    """
    if isinstance(sn, bool):
        return None
    if isinstance(sn, int):
        v = sn
    elif isinstance(sn, str):
        s = sn.strip()
        if s == "" or not _DIGITS_RE.fullmatch(s):
            return None
        # 防超长数字串（与 PHP 的 strlen(ltrim($s,'0')) > 8 一致）
        if len(s.lstrip("0")) > SN_LEN:
            return None
        v = int(s)
    else:
        return None
    if v < SN_MIN or v > SN_MAX:
        return None
    return v


def pad(sn):
    """8 位带前导零的字符串形式（等价 SnRule::pad，:205-208）。"""
    return "%08d" % sn


def luhn_ok(sn8):
    """标准 Luhn mod-10（等价 SnRule::luhnValid，:99-118）。

    对**整个字符串**计算：从最右位起、double=false 起步、每步翻转；
    double 时 d*=2，>9 则 -=9；总和 % 10 == 0 才合法。
    注意：本函数只看 Luhn，不看取值范围 —— "00000000" 的 Luhn 和是 0，
    数学上通过；它非法是因为**整值 0 是哨兵**（由 format_valid / 记录解析判）。
    """
    if not isinstance(sn8, str) or not _DIGITS_RE.fullmatch(sn8):
        return False
    total = 0
    double = False
    for ch in reversed(sn8):
        d = ord(ch) - 48
        if double:
            d *= 2
            if d > 9:
                d -= 9
        total += d
        double = not double
    return total % 10 == 0


def format_valid(sn):
    """格式校验（等价 SnRule::formatValid，:89-96）：
    ① 整值在 1..99999999（判整值，不判首位）
    ② 补足 8 位后 Luhn mod-10 通过
    """
    v = normalize(sn)
    return v is not None and luhn_ok(pad(v))


def check_digit(payload7):
    """由 7 位载荷算出校验位（等价 SnRule::checkDigit，:128-139）：逐个试。"""
    if not isinstance(payload7, str) or len(payload7) != SN_LEN - 1 \
            or not _DIGITS_RE.fullmatch(payload7):
        raise ValueError("载荷必须是 7 位十进制")
    for c in range(10):
        if luhn_ok(payload7 + str(c)):
            return c
    raise RuntimeError("无法算出校验位（不应发生）")


def compose(model, serial):
    """由型号位 + 流水号组装 SN（等价 SnRule::compose，:176-193）。"""
    if isinstance(model, bool) or not isinstance(model, int) or not (0 <= model <= 9):
        raise ValueError("型号位必须是 0..9")
    if isinstance(serial, bool) or not isinstance(serial, int) or not (0 <= serial <= 999999):
        raise ValueError("流水号必须是 0..999999")
    payload = "%d%06d" % (model, serial)
    sn = int(payload + str(check_digit(payload)))
    if sn == SN_INVALID:
        # 型号 0 + 流水号 000000 ⇒ 00000000，正是非法哨兵值
        raise ValueError(
            "型号位 0 + 流水号 000000 会得到 00000000（非法哨兵值），该组合不可用"
        )
    return sn


def first_serial(model):
    """某个型号位下第 1 个可用流水号（等价 SnRule::firstSerial，:199-202）。"""
    return 1 if model == 0 else 0


def model_digit(sn):
    """型号位 = 8 位定长形式的第 1 位（等价 SnRule::modelDigit）。"""
    return int(pad(sn)[0])


def serial_of(sn):
    """流水号（8 位补零后的第 2..7 位，6 位整数）。"""
    return int(pad(sn)[1:1 + SERIAL_LEN])


# ===========================================================================
# 产线入口的拒绝理由 / 修正建议
# ===========================================================================

def correction_hint(raw, v):
    """给非法 SN 一句可执行的修正建议。"""
    s = str(raw).strip()
    first = "首台 SN 由产线分配（本仓库不写死真实 SN）"

    if len(s) == 7 and _DIGITS_RE.fullmatch(s):
        c = check_digit(s)
        cand = s + str(c)
        if int(cand) == SN_INVALID:
            return ("按 7 位载荷 %s 补校验位得 %d，但 %s 是非法哨兵值"
                    "（型号 0 + 流水号 000000 不可用）；%s" % (s, c, cand, first))
        return ("按 7 位载荷 %s 补 Luhn 校验位 %d → 正确 8 位是 %s（整数 %d）"
                % (s, c, cand, int(cand)))

    p8 = pad(v)
    c = check_digit(p8[:7])
    cand = p8[:7] + str(c)
    if int(cand) == SN_INVALID:
        return ("%s 的正确校验位是 0，但 %s 是非法哨兵值"
                "（型号 0 + 流水号 000000 不可用）；%s" % (p8, cand, first))
    return "正确 8 位是 %s（整数 %d，Luhn 校验位 %d）" % (cand, int(cand), c)


def require_valid_sn(raw):
    """make-hex / make-hdr 的 SN 入口：1..99999999 且 Luhn 通过；否则抛 SnError。"""
    s = str(raw).strip()
    if s == "":
        raise SnError("SN 不能为空。\n  → 合法示例见 8 位 SN 规则（型号位 + 流水号 + Luhn 校验位）")
    if not _DIGITS_RE.fullmatch(s):
        raise SnError("SN 必须是纯十进制数字（不接受符号、空格、字母）: %r\n"
                      "  → 请传入 8 位 SN（型号位 + 流水号 + Luhn 校验位）" % raw)
    if len(s.lstrip("0")) > SN_LEN:
        raise SnError("SN 超过 8 位有效数字（最大 99999999）: %s" % s)
    v = int(s)
    if v == SN_INVALID:
        raise SnError("SN=0 是非法哨兵值（固件读取失败/未烧录/记录无效时返回 0），"
                      "不是合法 SN。\n"
                      "  → 请用 compose --model 0/1 --serial N 生成合法 SN")
    if v > SN_MAX:
        raise SnError("SN=%d 超出取值范围 1..99999999" % v)
    if not luhn_ok(pad(v)):
        raise SnError("Luhn mod-10 校验失败: %s（对整个 8 位串校验）\n  → %s"
                      % (pad(v), correction_hint(raw, v)))
    return v


def require_production_sn(raw):
    """在 SnRule 合法之外，再加 CUSO4 的型号位约束（只有 0/1 两种容量档）。"""
    sn = require_valid_sn(raw)
    model = model_digit(sn)
    if model not in FLAG_TO_CAP:
        raise SnError(
            "SN %s 的型号位是 %d，但 CUSO4 只有 0=8MB / 1=32MB 两种容量档"
            "（服务器 SnRule 本身允许型号位 0..9，本机型没有 2..9 的容量语义）。\n"
            "  → 请改用 --model 0（8MB）或 --model 1（32MB）"
            % (pad(sn), model))
    return sn


# ===========================================================================
# CRC16(MODBUS) 与记录格式
# ===========================================================================

def crc16_modbus(data):
    """CRC16/MODBUS: poly 0xA001 (reflected), init 0xFFFF, xorout 0.
    标准向量 crc16_modbus(b"123456789") == 0x4B37。"""
    crc = 0xFFFF
    for b in data:
        crc ^= b
        for _ in range(8):
            if crc & 1:
                crc = (crc >> 1) ^ 0xA001
            else:
                crc >>= 1
    return crc & 0xFFFF


def sn_record(sn):
    """16B SN02 记录: "SN02" + SN u32 BE + CRC16 over[0..7] + 6B 0。"""
    if not (SN_MIN <= sn <= SN_MAX):
        raise ValueError("SN 必须在 1..%d 之间（0 是非法哨兵值）" % SN_MAX)
    if not luhn_ok(pad(sn)):
        raise ValueError("SN %s 未通过 Luhn 校验，拒绝写记录" % pad(sn))
    if model_digit(sn) not in FLAG_TO_CAP:
        raise ValueError("SN %s 的型号位 %d 未定义 (CUSO4 只有 0/1)"
                         % (pad(sn), model_digit(sn)))
    body = SN_MAGIC + sn.to_bytes(4, "big")
    crc = crc16_modbus(body)
    return body + crc.to_bytes(2, "big") + b"\x00" * (SN_REC_SIZE - len(body) - 2)


def key_record(key, ver=KEY_VER, alg=KEY_ALG_HMAC_MD5, flags=KEY_FLAG_WRITE_PROTECT):
    """26B KEY1 记录: magic + ver + alg + key_len + flags + key(16B) + CRC16。"""
    if len(key) != KEY_KEY_LEN:
        raise ValueError("密钥必须是 %d 字节" % KEY_KEY_LEN)
    if not (0 <= ver <= 0xFF) or not (0 <= alg <= 0xFF) or not (0 <= flags <= 0xFF):
        raise ValueError("ver/alg/flags 必须是 0..255")
    body = (KEY_MAGIC + bytes([ver, alg, KEY_KEY_LEN, flags])
            + bytes(key))
    crc = crc16_modbus(body)
    return body + crc.to_bytes(2, "big")


def parse_sn_record(rec):
    """按固件/服务器同一判据解析 SN02; 返回 (sn, errors)。

    errors 为空才有效；sn 在记录结构无效时也尽量给出数值供诊断。
    """
    errs = []
    if len(rec) != SN_REC_SIZE:
        return 0, ["记录长度 %d != %d" % (len(rec), SN_REC_SIZE)]
    if rec[:4] != SN_MAGIC:
        return 0, ["Magic 不是 \"SN02\" (读回 %s)" % rec[:4]]
    stored = int.from_bytes(rec[SN_CRC_OFF:SN_CRC_OFF + 2], "big")
    calc = crc16_modbus(rec[:SN_CRC_OFF])
    if stored != calc:
        errs.append("CRC16 不符: 记录 0x%04X, 计算 0x%04X" % (stored, calc))
    if any(b != 0 for b in rec[SN_RESERVED_OFF:]):
        errs.append("reserved[10..15] 非 0 (规范要求恒 0)")
    sn = int.from_bytes(rec[4:8], "big")
    if sn == SN_INVALID:
        errs.append("SN = 0：非法哨兵值（未烧录/记录无效）")
    elif sn > SN_MAX:
        errs.append("SN 值 %d 超出 1..%d" % (sn, SN_MAX))
    else:
        if not luhn_ok(pad(sn)):
            errs.append("Luhn 校验失败（整个 8 位串）：%s" % pad(sn))
        if model_digit(sn) not in FLAG_TO_CAP:
            errs.append("型号位 %d 未定义 (CUSO4 只有 0=8MB / 1=32MB)" % model_digit(sn))
    return sn, errs


def parse_key_record(rec):
    """解析 KEY1; 返回 (fields, errors)。不返回/不打印 key 值。"""
    errs = []
    fields = {}
    if len(rec) != KEY_REC_SIZE:
        return fields, ["记录长度 %d != %d" % (len(rec), KEY_REC_SIZE)]
    if rec[:4] != KEY_MAGIC:
        return fields, ["Magic 不是 \"KEY1\" (读回 %s)" % rec[:4]]
    stored = int.from_bytes(rec[KEY_CRC_OFF:KEY_CRC_OFF + 2], "big")
    calc = crc16_modbus(rec[:KEY_CRC_OFF])
    if stored != calc:
        errs.append("CRC16 不符: 记录 0x%04X, 计算 0x%04X" % (stored, calc))
    fields = {
        "ver": rec[4],
        "alg": rec[5],
        "key_len": rec[6],
        "flags": rec[7],
        "key": bytes(rec[8:8 + KEY_KEY_LEN]),
    }
    if fields["key_len"] != KEY_KEY_LEN:
        errs.append("key_len=%d，本版固定 16" % fields["key_len"])
    return fields, errs


def qc_readback_payload(sn, uid, sn_ok, key_ok):
    """0x36 应答 14B: sn(4B BE) + uid(8B) + sn_record_ok + key_record_ok。"""
    if len(uid) != 8:
        raise ValueError("uid 必须是 8 字节")
    return (int(sn).to_bytes(4, "big") + bytes(uid)
            + bytes([1 if sn_ok else 0, 1 if key_ok else 0]))


# ===========================================================================
# 密钥输入（只从文件或环境变量；不打印、不接受命令行位置参数）
# ===========================================================================

def parse_key_hex(text):
    """把 32 位 hex（允许空格/冒号/连字符/0x 前缀）解析成 16B。"""
    if not isinstance(text, str):
        raise SnError("密钥必须是文本")
    s = re.sub(r"0[xX]", "", text)
    s = re.sub(r"[\s:,\-]", "", s)
    if not _HEX_RE.fullmatch(s) or len(s) != KEY_KEY_LEN * 2:
        raise SnError("密钥必须是 %d 位十六进制（= %d 字节）"
                      % (KEY_KEY_LEN * 2, KEY_KEY_LEN))
    return bytes.fromhex(s)


def read_key_input(args):
    """按 --key-file → 环境变量 CUSO4_KEY_HEX 的顺序取密钥。

    ⚠ 不提供"命令行位置参数"取密钥的路径（避免明文进 shell history）；
      错误信息里也不回显密钥内容。
    """
    path = getattr(args, "key_file", None)
    if path:
        try:
            with open(path, "r", encoding="utf-8") as f:
                text = f.read()
        except OSError as e:
            raise SnError("读不到 --key-file 指定的文件: %s" % e)
        return parse_key_hex(text)
    env = os.environ.get("CUSO4_KEY_HEX")
    if env:
        return parse_key_hex(env)
    raise SnError(
        "缺少设备密钥。请用 --key-file <文件> 或环境变量 CUSO4_KEY_HEX 提供 "
        "%d 位十六进制。\n"
        "  ⚠ 不要把密钥直接写在命令行上（会进 shell history）。" % (KEY_KEY_LEN * 2))


# ===========================================================================
# Intel HEX
# ===========================================================================

def hex_record(addr, rtype, data):
    body = bytearray([len(data), (addr >> 8) & 0xFF, addr & 0xFF, rtype]) + bytearray(data)
    chk = (-sum(body)) & 0xFF
    return ":" + "".join("%02X" % b for b in body) + "%02X" % chk


def write_hex(addr, data, out, full_page):
    """写 Intel HEX。full_page=True 时从页基址补 0xFF 到整页。"""
    if addr & (PAGE_SIZE - 1):
        raise ValueError("记录地址必须 4KB 页对齐")
    data = bytearray(data)
    if full_page:
        page = bytearray(b"\xFF" * PAGE_SIZE)
        page[:len(data)] = data
        data = page

    lines = []
    upper = (addr >> 16) & 0xFFFF
    lines.append(hex_record(0, 0x04, bytes([(upper >> 8) & 0xFF, upper & 0xFF])))
    base = addr & 0xFFFF
    for off in range(0, len(data), 16):
        chunk = bytes(data[off:off + 16])
        lines.append(hex_record(base + off, 0x00, chunk))
    lines.append(":00000001FF")

    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    return out


def parse_hex(path):
    """返回 {绝对地址: 字节}（Intel HEX 的 ELA/ESA 都支持）。"""
    mem = {}
    upper = 0
    with open(path, "r", encoding="utf-8") as f:
        for ln, raw in enumerate(f, 1):
            s = raw.strip()
            if not s:
                continue
            if not s.startswith(":"):
                raise ValueError("第 %d 行不是 Intel HEX 记录" % ln)
            b = bytes.fromhex(s[1:])
            if (-sum(b)) & 0xFF:
                raise ValueError("第 %d 行校验和错误" % ln)
            ll, addr, rtype = b[0], (b[1] << 8) | b[2], b[3]
            data = b[4:4 + ll]
            if rtype == 0x00:
                for i, v in enumerate(data):
                    mem[upper + addr + i] = v
            elif rtype == 0x01:
                break
            elif rtype == 0x04:
                upper = ((data[0] << 8) | data[1]) << 16
            elif rtype == 0x02:
                upper = ((data[0] << 8) | data[1]) << 4
    return mem


def _cover_check(mem, page_abs, label):
    """覆盖范围必须落在指定页内且不进入 BootLoader 区。"""
    errs = []
    if not mem:
        return ["文件里没有数据记录"]
    a_min, a_max = min(mem), max(mem)
    print("  覆盖范围 : 0x%05X ~ 0x%05X (%d 字节)" % (a_min, a_max, len(mem)))
    if a_min < page_abs or a_max >= page_abs + PAGE_SIZE:
        errs.append("写入范围越出 %s 页 (0x%05X~0x%05X)"
                    % (label, page_abs, page_abs + PAGE_SIZE - 1))
    if a_max >= BOOT_LOAD_ADDR:
        errs.append("写入范围进入 BootLoader 区 (>=0x%05X), 危险" % BOOT_LOAD_ADDR)
    return errs


def check(path):
    """校验 HEX：按 magic 自动识别 SN02 (0x77000) / KEY1 (0x74000)。"""
    mem = parse_hex(path)
    errs = []
    print("文件: %s" % path)
    if not mem:
        print("  [!] 文件里没有数据记录")
        return 1

    a_min = min(mem)
    if a_min < SN_ABS_ADDR:
        target = "key" if a_min >= KEY_ABS_ADDR else "?"
        page_abs = KEY_ABS_ADDR
    else:
        target = "sn"
        page_abs = SN_ABS_ADDR

    if target == "sn":
        rec = bytes(mem.get(SN_ABS_ADDR + i, 0xFF) for i in range(SN_REC_SIZE))
        print("  记录类型 : SN02 (16B)")
        print("  记录内容 : %s" % " ".join("%02X" % b for b in rec))
        print("  记录地址 : 绝对 0x%05X (相对 0x%04X)" % (SN_ABS_ADDR, SN_REL_ADDR))
        sn, rerrs = parse_sn_record(rec)
        errs.extend(rerrs)
        if sn != 0:
            model = model_digit(sn)
            cap = FLAG_TO_CAP.get(model)
            print("  SN       : %s  → 型号位 %d%s, 流水号 %06d, Luhn 校验位 %s"
                  % (pad(sn), model,
                     (" = %s 板 (%s)" % cap) if cap else " (型号位未定义)",
                     serial_of(sn), pad(sn)[-1]))
        print("  有效性   : magic ∧ CRC16 ∧ Luhn ∧ 型号位已定义 = %s"
              % ("有效" if not errs else "无效"))
        errs.extend(_cover_check(mem, SN_ABS_ADDR, "SN02"))
    elif target == "key":
        rec = bytes(mem.get(KEY_ABS_ADDR + i, 0xFF) for i in range(KEY_REC_SIZE))
        print("  记录类型 : KEY1 (26B)")
        print("  记录内容 : %s [8..23]=<16B 密钥, 已隐藏> %s"
              % (" ".join("%02X" % b for b in rec[:8]),
                 " ".join("%02X" % b for b in rec[24:26])))
        print("  记录地址 : 绝对 0x%05X (相对 0x%04X)" % (KEY_ABS_ADDR, KEY_REL_ADDR))
        fields, kerrs = parse_key_record(rec)
        errs.extend(kerrs)
        if fields:
            print("  ver/alg  : %d / %d" % (fields["ver"], fields["alg"]))
            print("  key_len  : %d" % fields["key_len"])
            print("  flags    : 0x%02X (bit0 写保护=%d)"
                  % (fields["flags"], 1 if fields["flags"] & KEY_FLAG_WRITE_PROTECT else 0))
            if not (fields["flags"] & KEY_FLAG_WRITE_PROTECT):
                print("  [!] 警告: flags.bit0=0 —— 产线记录应置写保护 (写完即锁)")
        print("  有效性   : magic ∧ CRC16 (key 值不显示) = %s"
              % ("有效" if not kerrs else "无效"))
        errs.extend(_cover_check(mem, KEY_ABS_ADDR, "KEY1"))
    else:
        errs.append("数据起点 0x%05X 不在 SN02 (0x%05X) 或 KEY1 (0x%05X) 页"
                    % (a_min, SN_ABS_ADDR, KEY_ABS_ADDR))

    if errs:
        print("  [!] 违规 %d 项:" % len(errs))
        for e in errs:
            print("     - " + e)
        return 1
    print("  [OK] 记录合法")
    return 0


# ===========================================================================
# 头文件生成
# ===========================================================================

def make_sn_hdr(sn, out):
    rec = sn_record(sn)
    p8 = pad(sn)
    model = model_digit(sn)
    serial = serial_of(sn)
    cap, part = FLAG_TO_CAP[model]
    chk = p8[-1]
    body = """/* 由 tools/sn_tool.py 生成 —— CH586M 一次性 SN02 烧录头 (路径 B)
 *
 * ⚠ 本文件按台生成、不入库（.gitignore 已忽略 sn_provision.h）。
 * 用法: 放到 User/ 下, 重新编译烧录; 固件在 main() 里检测到当前 SN 与
 *       SN_PROVISION_VALUE 不一致时写一次 (见 main.c 的 SN_PROVISION 分支),
 *       写完删掉本文件、恢复正式固件。
 *
 * SN 规则 (与服务器 SnRule 对齐):
 *   8 位 = 型号位(1) + 流水号(6) + Luhn mod-10 校验位(1), 取值 1..99999999;
 *   0 是非法哨兵值; 型号位 0 = 8MB 合法, 1 = 32MB。
 *   型号位   = %d (%s %s)
 *   流水号   = %06d
 *   校验位   = %s (Luhn, 由本工具算出)
 *   协议整数 = %du (无前导零)
 *   显示/广播= %s (8 位补零; 广播名 CUSO4_%s)
 *   记录     = %s (16B, 大端: "SN02"+SN+CRC16(MODBUS)+reserved)
 *   写入地址 = DataFlash 相对 0x%04X (片上绝对 0x%05X)
 */
#ifndef __SN_PROVISION_H__
#define __SN_PROVISION_H__

#define SN_PROVISION_VALUE   %du

#endif /* __SN_PROVISION_H__ */
""" % (model, cap, part, serial, chk, sn, p8, p8,
       " ".join("%02X" % b for b in rec), SN_REL_ADDR, SN_ABS_ADDR, sn)
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write(body)
    return out


def make_key_hdr(key, out, ver=KEY_VER, alg=KEY_ALG_HMAC_MD5,
                 flags=KEY_FLAG_WRITE_PROTECT):
    rec = key_record(key, ver, alg, flags)
    # 头文件里必须出现密钥字节 (固件要写进 DataFlash), 但注释/输出里绝不出现
    key_bytes = " ".join("0x%02X," % b for b in key)
    body = """/* 由 tools/sn_tool.py 生成 —— CH586M 一次性 KEY1 密钥烧录头 (路径 B)
 *
 * ⚠ 本文件按台生成、**不入库**（.gitignore 已忽略 key_provision.h）。
 *   ⚠⚠ 文件内容包含设备明文密钥: 用完立即删除, 不要提交/外发/落版本库。
 * 用法: 放到 User/ 下, 重新编译烧录; 固件只在 KEY_Valid()==0 时写一次,
 *       并强制置写保护位 flags.bit0 (见 main.c 的 KEY_PROVISION 分支)。
 *
 * KEY1 记录 (P7 §5.2; 26B, 大端):
 *   magic("KEY1") + ver + alg + key_len + flags + key(16B) + CRC16(MODBUS)
 *   记录版本 ver = %d
 *   算法/用途 alg = %d (1 = HMAC-MD5, P7 §5.4)
 *   key_len      = %d
 *   flags        = 0x%02X (bit0 = 写保护)
 *   CRC16        = 0x%04X (over 前 24B)
 *   写入地址     = DataFlash 相对 0x%04X (片上绝对 0x%05X)
 *
 * ⚠ 固件**不会**把密钥经任何 BLE 帧返回; 0x36 只回 key_record_ok。
 */
#ifndef __KEY_PROVISION_H__
#define __KEY_PROVISION_H__

#define KEY_PROVISION_VER    %du
#define KEY_PROVISION_ALG    %du
#define KEY_PROVISION_FLAGS  0x%02Xu
#define KEY_PROVISION_KEY_HEX { %s }

#endif /* __KEY_PROVISION_H__ */
""" % (ver, alg, KEY_KEY_LEN, flags,
       int.from_bytes(rec[KEY_CRC_OFF:KEY_CRC_OFF + 2], "big"),
       KEY_REL_ADDR, KEY_ABS_ADDR, ver, alg, flags, key_bytes)
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write(body)
    return out


# ===========================================================================
# 说明 / 命令行
# ===========================================================================

def info():
    print("CH586M 出厂身份记录（与服务器 SnRule / P7 §5.1-5.3 对齐）")
    print("  SN 结构 : 8 位十进制 = 型号位(1) + 流水号(6) + Luhn mod-10 校验位(1)")
    print("  SN 取值 : 1..99999999（8 位定长, 允许前导零）")
    print("            整数值 0 = 非法哨兵值; 型号位 0 合法 = 8MB")
    print("  型号位  : 0 = 8MB (W25Q64) / 1 = 32MB (W25Q256); CUSO4 只有 0/1")
    print("  首台    : 由产线分配")
    print("  SN02 记录: 16B = \"SN02\" + SN(u32 大端) + CRC16(MODBUS) + 6B reserved(0)")
    print("      地址: 相对 0x%04X (绝对 0x%05X), 与 0x7010 控制快照同页" %
          (SN_REL_ADDR, SN_ABS_ADDR))
    print("      有效: magic ∧ CRC16 ∧ Luhn ∧ 型号位已定义(0/1); 否则 SN_Read()=0")
    print("  KEY1 记录: 26B = \"KEY1\" + ver + alg + key_len(16) + flags + key(16B) + CRC16")
    print("      地址: 相对 0x%04X (绝对 0x%05X); flags.bit0 = 写保护" %
          (KEY_REL_ADDR, KEY_ABS_ADDR))
    print("      有效: magic ∧ CRC16; 密钥绝不经 BLE 返回 (0x36 只回 key_record_ok)")
    print("  0x36 应答: 14B = sn(4B 大端) + uid(8B) + sn_record_ok(1B) + key_record_ok(1B)")
    print("      uid = SDK GET_UNIQUE_ID() 的 8B, 按 Buffer 原始顺序上报")
    print("  基址    : CH586M DataFlash = 0x%05X~0x%05X (32KB, 手册表 2-3)" %
          (DF_BASE, DF_END))
    print("  烧录    : A) make-hex / make-key-hex → WCH-LinkUtility 烧 DataFlash")
    print("            B) make-hdr / make-key-hdr → 编进固件写一次 (按台生成, 不入库)")
    print("  命令    : compose --model 0 --serial 1")
    print("            make-hex <SN> / make-hdr <SN>")
    print("            make-key-hex --key-file <文件> [--page]")
    print("            make-key-hdr --key-file <文件> -o User/key_provision.h")
    print("            check <hex>   (按 magic 自动识别 SN02 / KEY1)")


def main():
    ap = argparse.ArgumentParser(description="CUSO4_CH586M SN02/KEY1 产线工具")
    sub = ap.add_subparsers(dest="cmd", required=False)

    p1 = sub.add_parser("make-hex", help="生成 SN02 的 Intel HEX（强制 Luhn）")
    p1.add_argument("sn", help="SN（1..99999999，允许前导零，必须过 Luhn）")
    p1.add_argument("-o", "--out", default=None)
    p1.add_argument("--page", action="store_true", help="整页 4KB (0xFF 补齐)")

    p2 = sub.add_parser("make-hdr", help="生成 sn_provision.h（固件一次性烧录）")
    p2.add_argument("sn", help="SN（1..99999999，允许前导零，必须过 Luhn）")
    p2.add_argument("-o", "--out", default="sn_provision.h")

    p3 = sub.add_parser("check", help="校验 SN02/KEY1 HEX（含 CRC/Luhn）")
    p3.add_argument("file")

    p4 = sub.add_parser("compose", help="由型号位 + 流水号生成 SN")
    p4.add_argument("--model", type=int, required=True,
                    help="型号位 0..9（CUSO4: 0=8MB, 1=32MB）")
    p4.add_argument("--serial", type=int, required=True,
                    help="6 位流水号 0..999999")

    p5 = sub.add_parser("make-key-hex", help="生成 KEY1 的 Intel HEX")
    p5.add_argument("--key-file", default=None,
                    help="含 32 位十六进制密钥的文件（或用环境变量 CUSO4_KEY_HEX）")
    p5.add_argument("-o", "--out", default="KEY1.hex")
    p5.add_argument("--page", action="store_true", help="整页 4KB (0xFF 补齐)")
    p5.add_argument("--ver", type=int, default=KEY_VER)
    p5.add_argument("--alg", type=int, default=KEY_ALG_HMAC_MD5)

    p6 = sub.add_parser("make-key-hdr", help="生成 key_provision.h")
    p6.add_argument("--key-file", default=None,
                    help="含 32 位十六进制密钥的文件（或用环境变量 CUSO4_KEY_HEX）")
    p6.add_argument("-o", "--out", default="key_provision.h")
    p6.add_argument("--ver", type=int, default=KEY_VER)
    p6.add_argument("--alg", type=int, default=KEY_ALG_HMAC_MD5)
    p6.add_argument("--flags", type=int, default=KEY_FLAG_WRITE_PROTECT)

    sub.add_parser("info", help="打印记录/地址/0x36 说明")

    a = ap.parse_args()
    if not a.cmd:
        ap.print_help()
        return 1
    if a.cmd == "info":
        info()
        return 0
    if a.cmd == "check":
        return check(a.file)

    if a.cmd == "compose":
        try:
            sn = compose(a.model, a.serial)
        except ValueError as e:
            print("[!] 拒绝生成: %s" % e, file=sys.stderr)
            return 2
        p8 = pad(sn)
        cap = FLAG_TO_CAP.get(a.model)
        print("型号位 %d + 流水号 %06d + Luhn 校验位 %s" % (a.model, a.serial, p8[-1]))
        print("  SN        : %d  (协议里的十进制整数, 无前导零)" % sn)
        print("  显示/广播 : %s  (8 位补零; 广播名 CUSO4_%s)" % (p8, p8))
        if cap:
            print("  容量      : %s 板 (%s)" % cap)
        else:
            print("  容量      : 型号位 %d 在 CUSO4 无定义" % a.model)
        if a.serial < 999999:
            nxt = compose(a.model, a.serial + 1)
            print("  下一台    : compose --model %d --serial %d  →  %s"
                  % (a.model, a.serial + 1, pad(nxt)))
        else:
            print("  下一台    : 型号位 %d 的流水号已到 999999" % a.model)
        return 0

    # make-hex / make-hdr
    if a.cmd in ("make-hex", "make-hdr"):
        try:
            sn = require_production_sn(a.sn)
        except SnError as e:
            print("[!] 拒绝生成: %s" % e, file=sys.stderr)
            return 2

        p8 = pad(sn)
        model = model_digit(sn)
        cap, part = FLAG_TO_CAP[model]
        rec = sn_record(sn)
        print("SN=%s (整数 %d)  型号位 %d = %s 板 (%s)  流水号 %06d  Luhn 校验位 %s"
              % (p8, sn, model, cap, part, serial_of(sn), p8[-1]))

        if a.cmd == "make-hex":
            out = a.out or ("SN_%s.hex" % p8)
            write_hex(SN_ABS_ADDR, rec, out, a.page)
            print("已生成 %s" % os.path.abspath(out))
            print("  记录: %s" % " ".join("%02X" % b for b in rec))
            print("  烧录地址: 片上绝对 0x%05X (DataFlash) —— 请确认烧录工具可编程"
                  " DataFlash 区," % SN_ABS_ADDR)
            print("            否则改用 make-hdr + 重新编译固件 (保底路径)。")
            return 0
        make_sn_hdr(sn, a.out)
        print("已生成 %s  (复制到 User/ 后重新编译烧录; 该文件按台生成、不入库)"
              % os.path.abspath(a.out))
        return 0

    # make-key-hex / make-key-hdr
    if a.cmd in ("make-key-hex", "make-key-hdr"):
        try:
            key = read_key_input(a)
            if a.cmd == "make-key-hdr":
                flags = a.flags
            else:
                flags = KEY_FLAG_WRITE_PROTECT
            rec = key_record(key, a.ver, a.alg, flags)
        except SnError as e:
            print("[!] 拒绝生成: %s" % e, file=sys.stderr)
            return 2
        except ValueError as e:
            print("[!] 拒绝生成: %s" % e, file=sys.stderr)
            return 2

        print("KEY1: ver=%d alg=%d key_len=%d flags=0x%02X (bit0 写保护=%d)"
              % (a.ver, a.alg, KEY_KEY_LEN, flags,
                 1 if flags & KEY_FLAG_WRITE_PROTECT else 0))
        print("  CRC16 = 0x%04X (over 前 24B); 密钥值不打印"
              % int.from_bytes(rec[KEY_CRC_OFF:KEY_CRC_OFF + 2], "big"))
        print("  记录地址: 相对 0x%04X (片上绝对 0x%05X)"
              % (KEY_REL_ADDR, KEY_ABS_ADDR))

        if a.cmd == "make-key-hex":
            write_hex(KEY_ABS_ADDR, rec, a.out, a.page)
            print("已生成 %s  (仅含 KEY1 记录; 密钥值未打印)" % os.path.abspath(a.out))
            print("  烧录地址: 片上绝对 0x%05X —— 请确认烧录工具可编程 DataFlash 区;"
                  % KEY_ABS_ADDR)
            print("            否则改用 make-key-hdr + 重新编译固件 (保底路径)。")
            return 0
        make_key_hdr(key, a.out, a.ver, a.alg, flags)
        print("已生成 %s  (复制到 User/ 后重新编译烧录; 该文件按台生成、不入库,"
              % os.path.abspath(a.out))
        print("  用完立即删除 —— 文件内含明文密钥, 不要提交/外发。）")
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
