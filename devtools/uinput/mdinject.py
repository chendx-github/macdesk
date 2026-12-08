#!/usr/bin/env python3
"""生成 evemu 设备描述+事件，交给设备上的 `uinput` 注入真实硬件级触摸。

用法:
  mdinject cal               两点校准（看应用侧收到的逻辑坐标）
  mdinject tap <lx> <ly>     单击
  mdinject sw <x1> <y1> <x2> <y2>
"""
import os, subprocess, sys, time

DEV = os.environ.get("ANDROID_SERIAL", "")   # 用法：ANDROID_SERIAL=<你的设备序列号> ./mdinject.py
NAT_W, NAT_H = 1080, 2400

EV_SYN, EV_KEY, EV_ABS = 0x00, 0x01, 0x03
ABS_X, ABS_Y = 0x00, 0x01
SLOT, TOUCHMAJ, WIDTHMAJ = 0x2F, 0x30, 0x31
MTX, MTY, MTID, MTPRESS = 0x35, 0x36, 0x39, 0x3A
BTN_TOUCH = 0x14A

# 逻辑坐标 → 自然坐标的映射（由 cal 校准后填入）
# 默认假设 ROT_90: lx = NAT_H-1-ny, ly = nx
MAP_NAME = "rot90"


def to_nat(lx, ly):
    if MAP_NAME == "rot90":
        return ly, NAT_H - 1 - lx
    if MAP_NAME == "rot270":
        return NAT_W - 1 - ly, lx
    return lx, ly


def bmp(bits, nbits):
    b = bytearray((nbits + 7) // 8)
    for x in bits:
        b[x // 8] |= 1 << (x % 8)
    return " ".join(f"{v:02x}" for v in b)


class Rec:
    def __init__(self):
        self.us = 800000          # 首个事件推迟 0.8s：给 InputReader 分类时间

    def e(self, type_, code, value, gap=1000):
        self.us += gap
        return f"E: {self.us//1000000}.{self.us%1000000:06d} {type_:04x} {code:04x} {value}"


def header(props="01 00 00 00 00 00 00 00"):
    absc = [ABS_X, ABS_Y, SLOT, TOUCHMAJ, WIDTHMAJ, MTX, MTY, MTID, MTPRESS]
    L = ["N: mdtouch", "I: 0018 1234 5678 0001", f"P: {props}",
         "B: 00 01", f"B: 01 {bmp([BTN_TOUCH], 0x2ff+1)}",
         f"B: 03 {bmp(absc, 0x3f+1)}"]
    for code, mx in [(ABS_X, NAT_W-1), (ABS_Y, NAT_H-1), (SLOT, 9), (TOUCHMAJ, 255),
                     (WIDTHMAJ, 255), (MTX, NAT_W-1), (MTY, NAT_H-1),
                     (MTID, 65535), (MTPRESS, 255)]:
        L.append(f"A: {code:02x} 0 {mx} 0 0 0")
    return L


def down(r, nx, ny, tid):
    return [r.e(EV_ABS, SLOT, 0), r.e(EV_ABS, MTID, tid), r.e(EV_ABS, MTX, nx),
            r.e(EV_ABS, MTY, ny), r.e(EV_ABS, TOUCHMAJ, 9), r.e(EV_ABS, WIDTHMAJ, 9),
            r.e(EV_ABS, MTPRESS, 102), r.e(EV_ABS, ABS_X, nx), r.e(EV_ABS, ABS_Y, ny),
            r.e(EV_KEY, BTN_TOUCH, 1), r.e(EV_SYN, 0, 0, 0)]


def move(r, nx, ny, tid):
    return [r.e(EV_ABS, SLOT, 0), r.e(EV_ABS, MTID, tid), r.e(EV_ABS, MTX, nx),
            r.e(EV_ABS, MTY, ny), r.e(EV_ABS, MTPRESS, 102), r.e(EV_SYN, 0, 0, 0)]


def up(r):
    return [r.e(EV_ABS, SLOT, 0), r.e(EV_ABS, MTID, -1, 200000),
            r.e(EV_ABS, MTPRESS, 0), r.e(EV_KEY, BTN_TOUCH, 0), r.e(EV_SYN, 0, 0, 0)]


def go(lines):
    open("/tmp/inject.ev", "w").write("\n".join(lines) + "\n")
    subprocess.run(["adb", "-s", DEV, "push", "/tmp/inject.ev", "/data/local/tmp/inject.ev"],
                   stdout=subprocess.DEVNULL, check=True)
    r = subprocess.run(["adb", "-s", DEV, "shell", "uinput /data/local/tmp/inject.ev 2>&1"],
                       capture_output=True, text=True)
    out = (r.stdout + r.stderr).strip()
    if out:
        print("uinput:", out[:200])


def cal():
    r = Rec()
    L = header() + down(r, 80, 200, 1) + up(r)
    go(L)
    time.sleep(0.3)
    r = Rec()
    L = header() + down(r, 900, 2200, 1) + up(r)
    go(L)


def tap(lx, ly, hold=120):
    nx, ny = to_nat(lx, ly)
    r = Rec()
    go(header() + down(r, nx, ny, 1) + up(r))


def sw(x1, y1, x2, y2):
    n1, m1 = to_nat(x1, y1)
    n2, m2 = to_nat(x2, y2)
    r = Rec()
    L = header() + down(r, n1, m1, 1)
    for i in range(1, 26):
        L += move(r, n1 + (n2-n1)*i//25, m1 + (m2-m1)*i//25, 1)
    L += up(r)
    go(L)


if __name__ == "__main__":
    m = sys.argv[1] if len(sys.argv) > 1 else "cal"
    if m == "cal":
        cal()
    elif m == "tap":
        tap(int(sys.argv[2]), int(sys.argv[3]))
    elif m == "sw":
        sw(*map(int, sys.argv[2:6]))
