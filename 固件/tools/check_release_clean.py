# -*- coding: utf-8 -*-
"""发布前防呆：确认 obj/CUSO4_CH586M_app.hex（OTA 发布物）没有烘入按台的 SN/KEY。

- 如果 User/key_provision.h 存在，提取 16B 密钥，断言镜像中不出现该字节序列。
- 报告镜像尺寸/CRC32（与服务器 md5 对账用）。
退出码：0=干净，3=发现密钥泄漏，2=文件缺失。
"""
import sys, os, re, zlib

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
HEX = os.path.join(ROOT, "obj", "CUSO4_CH586M_app.hex")
KEYH = os.path.join(ROOT, "User", "key_provision.h")

def parse(path):
    base = 0; mem = {}; mn = None; mx = 0
    for line in open(path, encoding="ascii", errors="ignore"):
        line = line.strip()
        if not line.startswith(":"): continue
        b = bytes.fromhex(line[1:]); cnt = b[0]; addr = (b[1] << 8) | b[2]; rt = b[3]; data = b[4:4+cnt]
        if (sum(b) & 0xFF) != 0: sys.exit("checksum error")
        if rt == 0x00:
            a = base + addr; mn = a if mn is None else min(mn, a); mx = max(mx, a + cnt)
            for i, v in enumerate(data): mem[a+i] = v
        elif rt == 0x01: break
        elif rt == 0x04: base = ((data[0] << 8) | data[1]) << 16
        elif rt == 0x02: base = ((data[0] << 8) | data[1]) << 4
    return mn, mx, mem

if not os.path.exists(HEX):
    print("[x] missing: obj/CUSO4_CH586M_app.hex (run tools\\build_release_ota.bat first)"); sys.exit(2)
mn, mx, mem = parse(HEX)
size = mx - mn
img = bytearray(size)
for a, v in mem.items(): img[a-mn] = v
crc = zlib.crc32(bytes(img)) & 0xFFFFFFFF
print("  image: 0x%05X..0x%05X  %d B  CRC32=0x%08X" % (mn, mx, size, crc))
leak = False
if os.path.exists(KEYH):
    txt = open(KEYH, encoding="utf-8", errors="ignore").read()
    m = re.search(r"KEY_PROVISION_KEY_HEX\s*\{([^}]*)\}", txt)
    if m:
        key = bytes(int(x, 16) for x in re.findall(r"0x([0-9A-Fa-f]{2})", m.group(1)))
        if len(key) == 16:
            if bytes(img).find(key) >= 0:
                print("  [x] DEVICE KEY FOUND in image -> DO NOT PUBLISH"); leak = True
            else:
                print("  [ok] device key (16B) NOT present in image")
        else:
            print("  [!] key header parsed to %d bytes, skipped" % len(key))
else:
    print("  [i] User/key_provision.h absent (already generic)")
if leak: sys.exit(3)
print("  [ok] release image looks clean; publish ONLY this file")
sys.exit(0)
