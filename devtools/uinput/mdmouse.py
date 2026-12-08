#!/usr/bin/env python3
"""造一个**真实鼠标** uinput 设备（EV_REL + BTN_LEFT），复现物理鼠标行为。

用法:
  mdmouse.py move <dx> <dy>    相对移动
  mdmouse.py click             左键单击
  mdmouse.py click <n>          连点 n 次
"""
import os, subprocess, sys

DEV = os.environ.get("ANDROID_SERIAL", "")   # 用法：ANDROID_SERIAL=<你的设备序列号> ./mdmouse.py
EV_SYN, EV_KEY, EV_REL = 0x00, 0x01, 0x02
REL_X, REL_Y = 0x00, 0x01
BTN_LEFT, BTN_RIGHT, BTN_MIDDLE = 0x110, 0x111, 0x112


def bmp(bits, nbits):
    b = bytearray((nbits + 7) // 8)
    for x in bits:
        b[x // 8] |= 1 << (x % 8)
    return " ".join(f"{v:02x}" for v in b)


class Rec:
    def __init__(self):
        self.us = 800000

    def e(self, t, c, v, gap=8000):
        self.us += gap
        # uinput 的 value 解析器只认非负十进制 → 负数转成 unsigned 32 位的十进制会溢出报错，
        # 这里改用 evemu 允许的负数直写；若仍失败则退化为"只发正值"
        return f"E: {self.us//1000000}.{self.us%1000000:06d} {t:04x} {c:04x} {v}"


def header():
    # P: 全 0（无 INPUT_PROP_DIRECT）→ 系统按"相对指针设备"分类
    return ["N: mdmouse", "I: 0018 1234 5679 0001", "P: 00 00 00 00 00 00 00 00",
            "B: 00 01",                                   # EV_SYN
            f"B: 01 {bmp([BTN_LEFT, BTN_RIGHT, BTN_MIDDLE], 0x2ff + 1)}",   # EV_KEY
            f"B: 02 {bmp([REL_X, REL_Y], 0x0f + 1)}"]     # EV_REL


def move(r, dx, dy):
    return [r.e(EV_REL, REL_X, dx), r.e(EV_REL, REL_Y, dy), r.e(EV_SYN, 0, 0)]


def down(r):
    return [r.e(EV_KEY, BTN_LEFT, 1), r.e(EV_SYN, 0, 0)]


def up(r):
    return [r.e(EV_KEY, BTN_LEFT, 0), r.e(EV_SYN, 0, 0)]


def go(lines):
    open("/tmp/mdmouse.ev", "w").write("\n".join(lines) + "\n")
    subprocess.run(["adb", "-s", DEV, "push", "/tmp/mdmouse.ev",
                    "/data/local/tmp/mdmouse.ev"],
                   stdout=subprocess.DEVNULL, check=True)
    r = subprocess.run(["adb", "-s", DEV, "shell", "uinput /data/local/tmp/mdmouse.ev 2>&1"],
                       capture_output=True, text=True)
    out = (r.stdout + r.stderr).strip()
    if out:
        print("uinput:", out[:300])


def rel(r, dx, dy):
    """分段发 REL（单次上限 127），返回事件行。负数在这里发不了（uinput 解析器只认无符号），
    所以"向左/上"用正数反向理解——由调用方保证只用正向位移。"""
    L = []
    while dx or dy:
        sx = max(-127, min(127, dx))
        sy = max(-127, min(127, dy))
        L += move(r, sx, sy)
        dx -= sx
        dy -= sy
    return L


def at(x, y, click_n=1):
    """先把光标推到左上角(0,0)，再正向位移到 (x,y) 点击（负数 REL 可用）。"""
    r = Rec()
    L = header()
    L += rel(r, -4000, -4000)      # 撞左上角
    L += rel(r, x, y)              # 精确移动到目标
    for _ in range(click_n):
        L += down(r) + up(r)
        r.us += 250000
    go(L)


def click(n=1):
    r = Rec()
    L = header()
    if n > 1:
        # 一个文件内多次点击（每次间隔 200ms）
        for _ in range(n):
            L += down(r)
            L += up(r)
            r.us += 200000
    else:
        L += down(r) + up(r)
    go(L)


if __name__ == "__main__":
    m = sys.argv[1] if len(sys.argv) > 1 else "click"
    if m == "move":
        r = Rec(); go(header() + move(r, int(sys.argv[2]), int(sys.argv[3])))
    elif m == "click":
        click(int(sys.argv[2]) if len(sys.argv) > 2 else 1)
    elif m == "at":
        at(int(sys.argv[2]), int(sys.argv[3]),
           int(sys.argv[4]) if len(sys.argv) > 4 else 1)
