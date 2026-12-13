"""Shared by this folder's scripts: CPU pinning and simulated games at every look of the sequential test."""
import ctypes
import os
from ctypes import wintypes

os.environ["OPENBLAS_NUM_THREADS"] = "1"


def pin_to_background_cpus():
    """Pins this process to CPUs 2-5 at Idle priority (the machine's rule for analysis scripts)."""
    kernel = ctypes.WinDLL("kernel32")
    kernel.GetCurrentProcess.restype = wintypes.HANDLE
    kernel.SetProcessAffinityMask.argtypes = [wintypes.HANDLE, ctypes.c_size_t]
    kernel.SetPriorityClass.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    process = kernel.GetCurrentProcess()
    kernel.SetProcessAffinityMask(process, 0x3C)
    kernel.SetPriorityClass(process, 0x40)


pin_to_background_cpus()
import numpy as np  # noqa: E402  (after pinning, so its threads inherit the mask)

GAMES = 50
LOOKS = np.arange(2, GAMES + 1, 2, dtype=np.float32)
WEIGHT = np.sqrt(LOOKS / GAMES)   # Wang-Tsiatis boundary, Delta = 0.25, on a squared statistic


def scores(rng, runs, mix, seat=0.0):
    """Scores (1, 0.5, 0) of `runs` series of games. mix = (win, draw, loss); seat = advantage of moving first."""
    win = mix[0] + np.where(np.arange(GAMES) % 2 == 0, seat, -seat) * min(mix[0], mix[2])
    roll = rng.random((runs, GAMES), dtype=np.float32)
    return np.where(roll < win, 1.0, np.where(roll < win + mix[1], 0.5, 0.0)).astype(np.float32)


def counts(series):
    """Cumulative wins, draws and losses at every look."""
    wins = np.cumsum(series == 1.0, axis=1, dtype=np.float32)[:, 1::2]
    draws = np.cumsum(series == 0.5, axis=1, dtype=np.float32)[:, 1::2]
    return wins, draws, LOOKS - wins - draws


def imbalance(x, y):
    total = x + y
    return np.divide((x - y) ** 2, total, out=np.zeros_like(total), where=total > 0)


def mix_statistic(a, b):
    """SequentialDifferenceTest.mixStatistic at every look."""
    return sum(imbalance(x, y) for x, y in zip(a, b)) * WEIGHT


def head_to_head_statistic(a):
    """SequentialDifferenceTest.headToHeadStatistic at every look."""
    return imbalance(a[0], a[2]) * WEIGHT
