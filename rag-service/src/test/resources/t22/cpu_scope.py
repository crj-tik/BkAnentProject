"""仅约束 T22 本地回放进程。原版和增强版使用同一份核心集合，退出后恢复。"""
from contextlib import contextmanager
import ctypes
import os
import struct


def select_processors(data, allowed):
    # 按 Windows 报告的性能类别选取，不按型号或核心编号猜测。保留父进程已有的限制。
    classes = {}
    offset = 0
    while offset < len(data):
        if len(data) - offset < 8:
            raise RuntimeError("不完整的 CPU 拓扑")
        size, kind = struct.unpack_from("<II", data, offset)
        if size < 8 or offset + size > len(data):
            raise RuntimeError("CPU 拓扑长度错误")
        if kind == 0:
            if size < 20:
                raise RuntimeError("CPU 核心记录不完整")
            group, index, level, flags = struct.unpack_from("<HB3xBB", data, offset + 12)
            if group != 0:
                raise RuntimeError("同类核心对照不支持跨处理器组")
            # 已划给其他进程的核心不可选。暂时停用的核心会随负载唤醒，无须改系统设置。
            if allowed & (1 << index) and (not flags & 2 or flags & 4):
                classes.setdefault(level, []).append(index)
        offset += size
    if not classes:
        raise RuntimeError("没有可用的同类核心")
    level = max(classes)
    return dict(mode="same-class", classes={str(k): v for k, v in classes.items()},
                selected=level, processors=len(classes[level]), mask=sum(1 << i for i in classes[level]))


class WindowsCpu:
    def __init__(self):
        if os.name != "nt":
            raise RuntimeError("--same-class 仅支持 Windows 本地对照")
        self.api = ctypes.WinDLL("kernel32", use_last_error=True)
        self.process = ctypes.c_void_p(-1)

    def mask(self):
        value, system = ctypes.c_size_t(), ctypes.c_size_t()
        if not self.api.GetProcessAffinityMask(self.process, ctypes.byref(value), ctypes.byref(system)):
            raise ctypes.WinError(ctypes.get_last_error())
        return value.value

    def apply(self, mask):
        if not self.api.SetProcessAffinityMask(self.process, ctypes.c_size_t(mask)):
            raise ctypes.WinError(ctypes.get_last_error())
        if self.mask() != mask:
            raise RuntimeError("回放进程 CPU 集合不符")

    def topology(self):
        size = ctypes.c_ulong()
        get = self.api.GetSystemCpuSetInformation
        get(None, 0, ctypes.byref(size), self.process, 0)
        if not size.value:
            raise ctypes.WinError(ctypes.get_last_error())
        data = ctypes.create_string_buffer(size.value)
        if not get(data, len(data), ctypes.byref(size), self.process, 0):
            raise ctypes.WinError(ctypes.get_last_error())
        return data.raw[:size.value]


@contextmanager
def cpu_scope(same_class, adapter=None):
    if not same_class:
        yield dict(mode="system", processors=0)
        return
    cpu = adapter or WindowsCpu()
    original = cpu.mask()
    plan = select_processors(cpu.topology(), original)
    try:
        # 仅本次运行器和随后派生的 JVM 继承。测量期间不重新挑选核心。
        cpu.apply(plan["mask"])
        yield plan
        if cpu.mask() != plan["mask"]:
            raise RuntimeError("回放期间 CPU 集合改变")
    finally:
        cpu.apply(original)
