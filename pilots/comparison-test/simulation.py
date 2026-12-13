"""Shared by this folder's scripts: CPU pinning, simulated games and the statistics of main.SequentialDifferenceTest
at every look.

Games are simulated per starting side. A side's results are cumulative (wins, draws, losses) arrays, one column per
look; a setting's results are the pair (games it started, games it did not start).
"""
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

MAX_GAMES = 40      # as in SequentialDifferenceTest, one game per starting side and look
TOLERANCE = 1e-4


def logit(score):
    return np.log(score / (1 - score))


def mix(skill, draw):
    """(win, draw) probability for an expected score of logistic(skill); `draw` is the draw share between equals."""
    score = 1 / (1 + np.exp(-skill))
    draws = draw * 4 * score * (1 - score)
    return score - draws / 2, draws


def side(rng, runs, win, draw, games):
    roll = rng.random((runs, games // 2), dtype=np.float32)
    wins = np.cumsum(roll < win, axis=1, dtype=np.float32)
    draws = np.cumsum((roll >= win) & (roll < win + draw), axis=1, dtype=np.float32)
    return wins, draws, np.arange(1, games // 2 + 1, dtype=np.float32) - wins - draws


def results(rng, runs, skill, draw, advantage, games=MAX_GAMES):
    """A setting's results against an opponent; `advantage` is what starting adds to the skill (in logits)."""
    return [side(rng, runs, *mix(skill + sign * advantage, draw), games) for sign in (1, -1)]


def looks(games=MAX_GAMES):
    return np.arange(2, games + 1, 2, dtype=np.float32)


def weight(games=MAX_GAMES):
    """Wang-Tsiatis boundary, Delta = 0.25, on a squared statistic."""
    return np.sqrt(looks(games) / games)


def stratified(a, b, games=MAX_GAMES):
    """Generalized Cochran-Mantel-Haenszel statistic (general association, 2 x 3 tables, one per starting side)."""
    n = looks(games) / 2
    scale = 1 / (4 * (2 * n - 1))
    win = loss = var_win = var_loss = covariance = 0
    for (wins_a, _, losses_a), (wins_b, _, losses_b) in zip(a, b):
        wins, losses = wins_a + wins_b, losses_a + losses_b
        win, loss = win + (wins_a - wins_b) / 2, loss + (losses_a - losses_b) / 2
        var_win = var_win + scale * wins * (2 * n - wins)
        var_loss = var_loss + scale * losses * (2 * n - losses)
        covariance = covariance - scale * wins * losses
    determinant = var_win * var_loss - covariance ** 2
    with np.errstate(all="ignore"):
        two = (win ** 2 * var_loss + loss ** 2 * var_win - 2 * win * loss * covariance) / determinant
        one = np.where(var_win >= var_loss, win ** 2 / var_win, loss ** 2 / var_loss)
    one = np.where(np.maximum(var_win, var_loss) > 1e-6, one, 0)
    return np.where(determinant > 1e-4, two, one) * weight(games)


def head_to_head(started, followed, games=MAX_GAMES):
    """Mantel's mean score statistic: the setting's results when it starts against its opponent's when that one starts."""
    (wins_a, _, losses_a), (losses_b, _, wins_b) = started, followed
    difference = (wins_a - losses_a) - (wins_b - losses_b)
    total = (wins_a - losses_a) + (wins_b - losses_b)
    n = looks(games)
    spread = n * (wins_a + losses_a + wins_b + losses_b) - total ** 2
    return np.divide(difference ** 2 * (n - 1), spread, out=np.zeros_like(spread), where=spread > 0.5) * weight(games)
